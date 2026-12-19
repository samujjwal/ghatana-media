package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.video.streaming.CanonicalVideoStreamFramePort;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaProjectTimelineContracts;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.ParentCancellationContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactContentReader;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaConsentAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobListSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobFinalizationDeadlineExceededException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputDescriptor;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionReadSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTimeStatus;
import com.ghatana.media.runtime.MediaStreamOutcomeUnknownException;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.LiveSessionOutputParent;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeStageDisposition;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputRegistrationReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.ghatana.media.runtime.MediaModalityContracts;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.DecoderProbeEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactFinalizationEvidence;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore;
import com.ghatana.media.runtime.MediaJobView;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaLifecycleOutboxSource;
import com.ghatana.media.runtime.MediaLifecycleProjection;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaJobRequestFingerprint.ProviderDescriptor;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.ReservationFacts;
import com.ghatana.media.runtime.MediaProductionSpecCompiler;
import com.ghatana.audiovideo.observability.MediaWorkflowMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Duration;
import java.time.Clock;
import java.time.format.DateTimeParseException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone Media Runtime composition for resumable artifacts, asynchronous jobs, and streams.
 *
 * <p>Codec, speech, vision, streaming, multimodal, and semantic-redaction implementations remain
 * provider-owned. This runtime owns lifecycle, durable state, routing, ordering, backpressure,
 * cancellation, consent verification, privacy-bound provider dispatch, fail-closed de-identified
 * promotion, and closure. External processing is never invoked with caller-asserted consent: a
 * composed {@link MediaConsentAuthority} must return an active decision bound to the request's
 * consent identity.
 *
 * <p>Instances can only be created through {@link #compose(Map)} in production so store/provider/
 * consent readiness, durability, production eligibility, and resource limits cannot be bypassed.
 *
 * @doc.type class
 * @doc.purpose Provide Media Runtime behavior
 * @doc.layer product
 * @doc.pattern Component
 */
public final class MediaRuntime implements AutoCloseable, MediaProcessingRuntimePort {
    /** A consent lookup must be current for the effect; older decisions fail closed. */
    private static final Duration MAX_CONSENT_DECISION_AGE = Duration.ofSeconds(30);
    private static final String WORKLOAD_SUBMIT_OPERATION_REF = "media.operation.job.submit.v1";
    private static final int WORKLOAD_SUBMIT_OPERATION_VERSION = 1;
    private static final String WORKLOAD_SUBMIT_OPERATION_SCOPE = MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE;
    private static final Set<String> WORKLOAD_VISION_V1_TARGET_OPERATION_REFS = Set.of(
            "media.operation.capability.media-vision-detect",
            "media.operation.capability.media-vision-classify",
            "media.operation.capability.media-vision-segment-image",
            "media.operation.capability.media-vision-segment-video",
            "media.operation.capability.media-vision-track-object",
            "media.operation.capability.media-vision-track-point",
            "media.operation.capability.media-vision-estimate-optical-flow",
            "media.operation.capability.media-vision-estimate-depth",
            "media.operation.capability.media-vision-estimate-surface-normals",
            "media.operation.capability.media-vision-estimate-human-pose",
            "media.operation.capability.media-vision-estimate-hand-pose",
            "media.operation.capability.media-vision-estimate-face-landmarks",
            "media.operation.capability.media-vision-analyze-expression",
            "media.operation.capability.media-vision-analyze-gaze",
            "media.operation.capability.media-vision-matte-foreground-background",
            "media.operation.capability.media-vision-segment-motion",
            "media.operation.capability.media-vision-estimate-saliency",
            "media.operation.capability.media-vision-classify-scene",
            "media.operation.capability.media-vision-detect-shot-boundary",
            "media.operation.capability.media-vision-estimate-camera-motion",
            "media.operation.capability.media-vision-scene-text-region-track",
            "media.operation.capability.media-vision-scene-text-observation-create");
    private static final Set<String> WORKLOAD_MULTIMODAL_V1_TARGET_OPERATION_REFS = Set.of(
            "media.operation.capability.media-multimodal-analyze-cross-modal",
            "media.operation.capability.media-multimodal-describe",
            "media.operation.capability.media-multimodal-summarize",
            "media.operation.capability.media-multimodal-extract-structured",
            "media.operation.capability.media-multimodal-associate-speaker-face",
            "media.operation.capability.media-multimodal-relate-scene-audio",
            "media.operation.capability.media-multimodal-observe-source-grounded");
    private static final Duration MAX_WORKLOAD_DELEGATION_LIFETIME = Duration.ofMinutes(55);
    private static final String JOB_CANCELLATION_OPERATION = "media.operation-slice.cancel-job";
    private static final String DEV_ONLY_JOB_CANCELLATION_OPERATION = "media.operation-slice.cancel-job";
    private static final Logger log = LoggerFactory.getLogger(MediaRuntime.class);
    private static final Logger audit = LoggerFactory.getLogger("media.auditTrail");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String META_CONSENT_ID = "governance.consentId";
    private static final String META_PURPOSE = "governance.purpose";
    private static final String META_CLASSIFICATION = "governance.classification";
    private static final String META_RESIDENCY = "governance.residency";
    private static final String META_ALLOWED_REGIONS = "governance.allowedRegions";
    private static final String META_EXTERNAL_ALLOWED = "governance.externalProcessingAllowed";
    private static final String META_RETENTION_POLICY = "governance.retentionPolicy";
    private static final String META_PROVIDER_RETENTION_ALLOWED = "governance.providerRetentionAllowed";
    private static final String META_BIOMETRIC_ALLOWED = "governance.biometricProcessingAllowed";
    private static final String META_BIOMETRIC_BASIS = "governance.biometricProcessingBasis";
    private static final String META_BIOMETRIC_SENSITIVITY = "governance.biometricSensitivity";
    private static final String META_AUTOMATION_RISK = "governance.automationRisk";
    private static final String META_CONSENT_VERIFIED = "governance.consentVerified";
    private static final String META_CONSENT_AUTHORITY = "governance.consentAuthorityId";
    private static final String META_CONSENT_VERIFIED_AT = "governance.consentVerifiedAt";
    private static final String META_CONSENT_EXPIRES_AT = "governance.consentExpiresAt";
    private static final String META_CONSENT_ALLOWED_PURPOSES = "governance.consentAllowedPurposes";
    private static final String META_CONSENT_ALLOWED_REGIONS = "governance.consentAllowedRegions";
    private static final String META_CONSENT_EXTERNAL_ALLOWED = "governance.consentExternalProcessingAllowed";
    private static final String META_CONSENT_BIOMETRIC_ALLOWED = "governance.consentBiometricProcessingAllowed";
    private static final String META_CONSENT_ALLOWED_PROVIDER_RETENTION = "governance.consentAllowedProviderRetention";
    private static final Set<String> BIOMETRIC_PROCESSING_PARAMETER_KEYS = Set.of(
            "biometric", "biometricProcessing", "faceDetection", "faceRecognition",
            "speakerIdentification", "speakerEmbedding", "voicePrint", "voiceprint",
            "voiceClone", "voiceCloning");
    /** Wave-2 job types with an evidence-bearing source-rights dispatch path. */
    private static final Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType>
            WAVE2_SOURCE_RIGHTS_JOB_TYPES = Set.of(
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT,
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.VISION,
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL);
    private static final Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType>
            PRODUCTION_SOURCE_RIGHTS_JOB_TYPES = Set.of(
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT,
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.TEXT_TO_SPEECH,
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.VISION,
                    com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL);
    /** Exact PDP-1 v1 VISION operations whose successful inline result has zero MediaArtifact outputs. */
    private static final Set<String> VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS = Set.of(
            "media.operation.capability.media-vision-detect",
            "media.operation.capability.media-vision-classify",
            "media.operation.capability.media-vision-segment-image",
            "media.operation.capability.media-vision-segment-video",
            "media.operation.capability.media-vision-track-object",
            "media.operation.capability.media-vision-track-point",
            "media.operation.capability.media-vision-estimate-optical-flow",
            "media.operation.capability.media-vision-estimate-depth",
            "media.operation.capability.media-vision-estimate-surface-normals",
            "media.operation.capability.media-vision-estimate-human-pose",
            "media.operation.capability.media-vision-estimate-hand-pose",
            "media.operation.capability.media-vision-estimate-face-landmarks",
            "media.operation.capability.media-vision-analyze-expression",
            "media.operation.capability.media-vision-analyze-gaze",
            "media.operation.capability.media-vision-matte-foreground-background",
            "media.operation.capability.media-vision-segment-motion",
            "media.operation.capability.media-vision-estimate-saliency",
            "media.operation.capability.media-vision-classify-scene",
            "media.operation.capability.media-vision-detect-shot-boundary",
            "media.operation.capability.media-vision-estimate-camera-motion");

    private final MediaRuntimeConfig config;
    private final MediaArtifactStore artifactStore;
    private final MediaJobStore jobStore;
    private final MediaStreamSessionStore streamStore;
    private final MediaConsentAuthority consentAuthority;
    private final MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority;
    private final com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority;
    /** Statement-recording authority over the selected durable attestation store; internal composition only. */
    private final com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration;
    /** Optional server-side catalog ingestion hook; configured only when a product license catalog is mounted. */
    private volatile MediaVerifiedLicenseIngestion verifiedLicenseIngestion;
    private final MediaTranscriptStore transcriptStore;
    private final com.ghatana.media.runtime.MediaSttLanguageQualification.Registry sttLanguageQualifications;
    private final Clock clock;
    private final MediaSemanticRedactionRuntime semanticRedaction;
    private final MediaLifecycleEventPublisher lifecyclePublisher;
    private final List<MediaLifecycleOutboxSource> lifecycleOutboxSources;
    private final MediaNativeLifecycleFeedService nativeLifecycleFeed;
    /** One Shared policy engine shared by both Postgres policy adapters; closed after those adapters. */
    private final MediaSharedPolicyRuntime sharedPolicyRuntime;
    private final PrometheusMeterRegistry metricsRegistry;
    private final MediaConnectionPoolMeters connectionPoolMeters;
    private final MediaSourceAuthorizationMeters sourceAuthorizationMeters;
    final MediaTranscodeAdmissionMetrics transcodeAdmissionMetrics;
    private volatile MediaSpeechGrpcServer devSpeechGrpc;
    private final MediaDevRenderAdmission devAdmission;
    private final MediaWorkflowMetrics workflowMetrics;
    /** Optional Shared user-issued delegation; configured only for an explicitly required workload lane. */
    private final MediaJobWorkloadDelegation workloadDelegation;

    /** Exact source-use decision held from the pre-read boundary through output registration. */
    record WorkspaceBoundSourceUse(MediaSourceAuthorizationContracts.Request request,
                                   MediaSourceAuthorizationContracts.Evidence evidence,
                                   MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) { }

    static final class SourceUseAuthorizationException extends SecurityException {
        private final MediaSourceAuthorizationContracts.Status status;

        SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status status) {
            super("current workspace-bound source-use authority did not allow project rendering");
            this.status = Objects.requireNonNull(status, "status");
        }

        MediaSourceAuthorizationContracts.Status status() { return status; }
    }

    /** Sticky user cancellation shared with the exact composite-render invocation before it is scheduled. */
    private static final class CanonicalRenderCancellation {
        private final String tenantId;
        private final String principalId;
        private final String requestId;
        private final BoundedProcessRunner.CancellationSource signal =
                new BoundedProcessRunner.CancellationSource();
        private final AtomicReference<String> cancellationRequestId = new AtomicReference<>();

        private CanonicalRenderCancellation(ProcessingJob job) {
            tenantId = job.tenantId();
            principalId = job.principalId();
            requestId = job.requestId();
        }

        private boolean matches(String tenant, String principal, String request) {
            return tenantId.equals(tenant) && principalId.equals(principal) && requestId.equals(request);
        }

        private void request(String cancellationId) {
            String prior = cancellationRequestId.get();
            if (prior == null) cancellationRequestId.compareAndSet(null, cancellationId);
            prior = cancellationRequestId.get();
            if (!Objects.equals(prior, cancellationId)) {
                throw new IllegalStateException("canonical render already has a different cancellation request");
            }
            signal.cancel();
        }

        private String cancellationRequestId() { return cancellationRequestId.get(); }

        private boolean wasRequestedBy(String cancellationId) {
            return signal.isCancelled() && Objects.equals(cancellationRequestId.get(), cancellationId);
        }
    }

    private final List<MediaProcessingProvider> processingProviders;
    private final List<MediaStreamingProvider> streamingProviders;
    private final ConcurrentMap<String, JobControl> activeJobs = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CanonicalRenderCancellation> activeCanonicalRenderCancellations =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> workloadAdmissionLocks = new ConcurrentHashMap<>();
    private final Set<String> activeRecorderRenderJobs = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, StreamControl> activeStreams = new ConcurrentHashMap<>();
    /** Serializes provider dispatch and persisted cursor updates for each stream session. */
    private final ConcurrentMap<String, Object> streamOperationLocks = new ConcurrentHashMap<>();
    /** A close fence is installed before waiting for the session lock held by an active frame. */
    private final Set<String> closingStreams = ConcurrentHashMap.newKeySet();
    /** The raw provider future lets an authorized close request cancel in-flight work promptly. */
    private final ConcurrentMap<String, CompletableFuture<StreamAck>> activeStreamFrames =
            new ConcurrentHashMap<>();
    private final Semaphore concurrency;
    private final MediaTranscodeActivationScheduler transcodeActivationScheduler;
    private final AtomicInteger recorderRenderThreadSequence = new AtomicInteger();
    private static final int SOURCE_RIGHTS_CHECK_CONCURRENCY = 8;
    private static final String RECORDER_OUTPUT_SCHEMA = "media.recorder.canonical-render-output.v1";
    private static final Duration SOURCE_RIGHTS_CHECK_BUDGET = Duration.ofSeconds(10);
    private final Object sourceRightsExecutorLifecycle = new Object();
    private final AtomicInteger sourceRightsThreadSequence = new AtomicInteger();
    private ThreadPoolExecutor sourceRightsExecutor;
    /**
     * Bounded, no-queue workers for accepted canonical recorder renders. Admission permits are reserved
     * before durable job creation, so each accepted job has an immediately available worker slot.
     */
    private final ThreadPoolExecutor recorderRenderExecutor;
    /** Per-tenant fairness bound; a single tenant cannot exhaust the global pool. */
    private final ConcurrentMap<String, Semaphore> tenantConcurrency = new ConcurrentHashMap<>();
    private final String workerId = "media-worker-" + UUID.randomUUID();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    // Guarded by close() so a timed-out activation shutdown can be retried.
    private boolean closeCompleted;
    // Only the coarse HTTP gate shares this observation. Operation authorization and
    // provider admission continue to use their current authorities.
    private final MediaRequestReadiness requestReadiness =
            new MediaRequestReadiness(this::ready, System::nanoTime, Duration.ofSeconds(2));
    /** Coordinates verified artifact copies with shutdown of the underlying artifact store. */
    private final Object artifactReadLifecycle = new Object();
    private final String artifactReadStagingPrefix = "media-source-read-" + UUID.randomUUID() + "-";
    private final ThreadLocal<Integer> artifactCopyDepth = new ThreadLocal<>();
    private int activeArtifactCopies;
    private final ScheduledExecutorService recoveryScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "media-job-recovery");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService lifecycleBridgeScheduler;
    private final AtomicInteger lifecycleBridgeThreadSequence = new AtomicInteger();
    private MediaNativeLifecycleSubscriberWorker nativeLifecycleSubscriberWorker;
    private volatile MediaGrpcCapture grpcCapture;

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders) {
        this(
                config, artifactStore, jobStore, streamStore, consentAuthority,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                MediaLifecyclePublisher.disabled(),
                processingProviders, streamingProviders);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            MediaNativeLifecycleFeedService nativeLifecycleFeed) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                MediaLifecyclePublisher.disabled(), processingProviders, streamingProviders,
                loadUnique(MediaLifecycleOutboxSource.class, source -> source.getClass().getName()),
                null, null, Clock.systemUTC(), null, nativeLifecycleFeed);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction, lifecyclePublisher,
                processingProviders, streamingProviders, loadUnique(MediaLifecycleOutboxSource.class,
                        source -> source.getClass().getName()));
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                null, null, Clock.systemUTC());
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                sourceAuthorizationAuthority, transcriptStore, clock, null);
    }

    MediaRuntime(
            MediaRuntimeConfig config, MediaArtifactStore artifactStore, MediaJobStore jobStore,
            MediaStreamSessionStore streamStore, MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction, MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders, List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            com.ghatana.media.runtime.MediaSttLanguageQualification.Registry languageQualifications, Clock clock) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction, lifecyclePublisher,
                processingProviders, streamingProviders, lifecycleOutboxSources, sourceAuthorizationAuthority,
                transcriptStore, clock, null, MediaNativeLifecycleFeedService.unavailable(), null, null, null,
                null, languageQualifications);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                sourceAuthorizationAuthority, transcriptStore, clock, rightsConsentAdministration,
                MediaNativeLifecycleFeedService.unavailable());
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                sourceAuthorizationAuthority, transcriptStore, clock, rightsConsentAdministration,
                nativeLifecycleFeed, null);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed,
            MediaSharedPolicyRuntime sharedPolicyRuntime) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                sourceAuthorizationAuthority, transcriptStore, clock, rightsConsentAdministration,
                nativeLifecycleFeed, sharedPolicyRuntime, null);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed,
            MediaSharedPolicyRuntime sharedPolicyRuntime,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                lifecyclePublisher, processingProviders, streamingProviders, lifecycleOutboxSources,
                sourceAuthorizationAuthority, transcriptStore, clock, rightsConsentAdministration,
                nativeLifecycleFeed, sharedPolicyRuntime, transcodeProfileAuthority, null);
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed,
            MediaSharedPolicyRuntime sharedPolicyRuntime,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority,
            MediaJobWorkloadDelegation workloadDelegation) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction, lifecyclePublisher,
                processingProviders, streamingProviders, lifecycleOutboxSources, sourceAuthorizationAuthority,
                transcriptStore, clock, rightsConsentAdministration, nativeLifecycleFeed, sharedPolicyRuntime,
                transcodeProfileAuthority, workloadDelegation, null);
    }

    private MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed,
            MediaSharedPolicyRuntime sharedPolicyRuntime,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority,
            MediaJobWorkloadDelegation workloadDelegation,
            com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Authority multimodalAuthority) {
        this(config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction, lifecyclePublisher,
                processingProviders, streamingProviders, lifecycleOutboxSources, sourceAuthorizationAuthority,
                transcriptStore, clock, rightsConsentAdministration, nativeLifecycleFeed, sharedPolicyRuntime,
                transcodeProfileAuthority, workloadDelegation, multimodalAuthority,
                com.ghatana.media.runtime.MediaSttLanguageQualification.Registry.empty());
    }

    MediaRuntime(
            MediaRuntimeConfig config,
            MediaArtifactStore artifactStore,
            MediaJobStore jobStore,
            MediaStreamSessionStore streamStore,
            MediaConsentAuthority consentAuthority,
            MediaSemanticRedactionRuntime semanticRedaction,
            MediaLifecycleEventPublisher lifecyclePublisher,
            List<MediaProcessingProvider> processingProviders,
            List<MediaStreamingProvider> streamingProviders,
            List<MediaLifecycleOutboxSource> lifecycleOutboxSources,
            MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority,
            MediaTranscriptStore transcriptStore,
            Clock clock,
            com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration,
            MediaNativeLifecycleFeedService nativeLifecycleFeed,
            MediaSharedPolicyRuntime sharedPolicyRuntime,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority,
            MediaJobWorkloadDelegation workloadDelegation,
            com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Authority multimodalAuthority,
            com.ghatana.media.runtime.MediaSttLanguageQualification.Registry sttLanguageQualifications) {
        this.nativeLifecycleFeed = java.util.Objects.requireNonNull(nativeLifecycleFeed, "nativeLifecycleFeed");
        this.sharedPolicyRuntime = sharedPolicyRuntime;
        this.rightsConsentAdministration = rightsConsentAdministration;
        this.config = java.util.Objects.requireNonNull(config, "config");
        this.artifactStore = java.util.Objects.requireNonNull(artifactStore, "artifactStore");
        this.jobStore = java.util.Objects.requireNonNull(jobStore, "jobStore");
        this.streamStore = java.util.Objects.requireNonNull(streamStore, "streamStore");
        this.consentAuthority = consentAuthority;
        this.sourceAuthorizationAuthority = sourceAuthorizationAuthority;
        this.transcodeProfileAuthority = transcodeProfileAuthority;
        this.workloadDelegation = workloadDelegation;
        this.transcriptStore = transcriptStore;
        this.sttLanguageQualifications = java.util.Objects.requireNonNull(sttLanguageQualifications, "sttLanguageQualifications");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.semanticRedaction = java.util.Objects.requireNonNull(semanticRedaction, "semanticRedaction");
        this.lifecyclePublisher = java.util.Objects.requireNonNull(lifecyclePublisher, "lifecyclePublisher");
        this.lifecycleOutboxSources = List.copyOf(lifecycleOutboxSources);
        this.metricsRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        this.connectionPoolMeters = new MediaConnectionPoolMeters(metricsRegistry);
        this.sourceAuthorizationMeters = new MediaSourceAuthorizationMeters(metricsRegistry, sourceAuthorizationAuthority);
        this.transcodeAdmissionMetrics = new MediaTranscodeAdmissionMetrics(metricsRegistry);
        this.workflowMetrics = new MediaWorkflowMetrics(metricsRegistry, "launcher");
        refreshEventPlaneBridgeMetric();
        this.devAdmission = new MediaDevRenderAdmission(metricsRegistry,
                config.devRenderMaxConcurrent(), config.devRenderMaxConcurrentPerTenant());
        this.recorderRenderExecutor = new ThreadPoolExecutor(
                0,
                config.devRenderMaxConcurrent(),
                30,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                task -> {
                    Thread thread = new Thread(task,
                            "media-recorder-render-" + recorderRenderThreadSequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.recorderRenderExecutor.allowCoreThreadTimeOut(true);
        this.processingProviders = MediaMultimodalComposition.compose(this, processingProviders, multimodalAuthority);
        this.streamingProviders = List.copyOf(streamingProviders);
        this.concurrency = new Semaphore(config.maximumConcurrentJobs(), true);
        io.micrometer.core.instrument.Gauge.builder("media.runtime.jobs.concurrency.limit", config,
                        MediaRuntimeConfig::maximumConcurrentJobs)
                .description("Configured global job concurrency limit").register(metricsRegistry);
        io.micrometer.core.instrument.Gauge.builder("media.runtime.jobs.per_tenant.limit", config,
                        MediaRuntimeConfig::maximumConcurrentJobsPerTenant)
                .description("Configured per-tenant job concurrency limit; zero means unlimited")
                .register(metricsRegistry);
        io.micrometer.core.instrument.Gauge.builder("media.runtime.jobs.permits.available", concurrency,
                        Semaphore::availablePermits)
                .description("Currently available global job concurrency permits").register(metricsRegistry);
        io.micrometer.core.instrument.Gauge.builder("media.runtime.capture.sessions.active", activeStreams, Map::size)
                .description("Locally tracked active audio, video and multimodal stream sessions")
                .register(metricsRegistry);
        this.transcodeActivationScheduler = new MediaTranscodeActivationScheduler(
                Math.min(4, config.maximumConcurrentJobs()), 256, transcodeAdmissionMetrics);
        bindDelegatedProviderCapabilities(this.processingProviders, config.productionLike());
        reconcileRecoverableJobs(true);
        pruneDevFfmpegSpool();
        recoveryScheduler.scheduleWithFixedDelay(() -> {
            if (closed.get()) return;
            try { reconcileExpiredAttempts(); }
            catch (RuntimeException failure) {
                audit.error("MEDIA_JOB_RECOVERY_PASS_FAILED failureType={}", failure.getClass().getSimpleName());
            }
            pruneDevFfmpegSpool();
        }, 30, 30, TimeUnit.SECONDS);
        if (safeReady(lifecyclePublisher::ready)) {
            lifecycleBridgeScheduler = Executors.newScheduledThreadPool(2, task -> {
                Thread thread = new Thread(task,
                        "media-event-plane-bridge-" + lifecycleBridgeThreadSequence.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
            lifecycleBridgeScheduler.scheduleWithFixedDelay(this::drainLifecycleBridge,
                    0, 30, TimeUnit.SECONDS);
            lifecycleBridgeScheduler.scheduleWithFixedDelay(this::reconcileUnknownLifecycleOutbox,
                    0, 30, TimeUnit.SECONDS);
        } else {
            lifecycleBridgeScheduler = null;
        }
    }

    private void drainLifecycleBridge() {
        if (closed.get() || !safeReady(lifecyclePublisher::ready)) return;
        for (MediaLifecycleOutboxSource source : lifecycleOutboxSources) {
            try { source.publishConfirmed(lifecyclePublisher, 100); }
            catch (RuntimeException failure) {
                audit.error("MEDIA_LIFECYCLE_OUTBOX_DRAIN_FAILED source={} failureType={}",
                        source.getClass().getSimpleName(), failure.getClass().getSimpleName());
            }
        }
        refreshEventPlaneBridgeMetric();
    }

    private void reconcileUnknownLifecycleOutbox() {
        if (closed.get() || !safeReady(lifecyclePublisher::ready)) return;
        for (MediaLifecycleOutboxSource source : lifecycleOutboxSources) {
            try {
                int reconciled = source.reconcileUnknown(lifecyclePublisher, 10);
                if (reconciled > 0) {
                    audit.info("MEDIA_LIFECYCLE_OUTBOX_UNKNOWN_RECONCILED source={} rows={}",
                            source.getClass().getSimpleName(), reconciled);
                }
            } catch (RuntimeException failure) {
                audit.error("MEDIA_LIFECYCLE_OUTBOX_UNKNOWN_RECONCILIATION_FAILED source={} failureType={}",
                        source.getClass().getSimpleName(), failure.getClass().getSimpleName());
            }
        }
        refreshEventPlaneBridgeMetric();
    }

    /**
     * Bounded DEV ffmpeg spool pruning, run at startup and on every recovery pass. A directory is removed only when
     * its job is terminal in the job store; see {@link MediaDevFfmpegTranscodeProvider#pruneTerminalAttempts}.
     */
    private void pruneDevFfmpegSpool() {
        for (MediaProcessingProvider provider : processingProviders) {
            if (!(provider instanceof MediaDevFfmpegTranscodeProvider transcode)) continue;
            try {
                int pruned = transcode.pruneTerminalAttempts((tenantId, jobId) -> jobStore.find(tenantId, jobId)
                                .map(job -> job.status() == JobStatus.COMPLETED || job.status() == JobStatus.FAILED
                                        || job.status() == JobStatus.CANCELLED)
                                .orElse(false),
                        Instant.now(), 256);
                if (pruned > 0) audit.info("MEDIA_DEV_FFMPEG_SPOOL_PRUNED directories={}", pruned);
            } catch (java.io.IOException | RuntimeException failure) {
                audit.error("MEDIA_DEV_FFMPEG_SPOOL_PRUNE_FAILED failureType={}", failure.getClass().getSimpleName());
            }
        }
    }

    public static MediaRuntime compose(Map<String, String> environment) {
        return compose(environment, com.ghatana.media.runtime.MediaSttLanguageQualification.Registry.empty());
    }

    /** Compose with qualification facts supplied by a trusted programmatic owner. */
    public static MediaRuntime compose(Map<String, String> environment,
            com.ghatana.media.runtime.MediaSttLanguageQualification.Registry languageQualifications) {
        java.util.Objects.requireNonNull(languageQualifications, "languageQualifications");
        MediaRuntimeConfig config = MediaRuntimeConfig.fromEnvironment(environment);
        if (!config.runtimeEnabled()) throw new IllegalStateException("Media Runtime is disabled");

        MediaArtifactStore artifactStore = null;
        MediaJobStore jobStore = null;
        MediaStreamSessionStore streamStore = null;
        MediaConsentAuthority consentAuthority = null;
        MediaSourceAuthorizationContracts.Authority sourceAuthorizationAuthority = null;
        MediaSourceAuthorizationContracts.Authority selectedSourceAuthorizationAuthority = null;
        com.ghatana.media.runtime.MediaTranscodeProfileAuthority transcodeProfileAuthority = null;
        com.ghatana.media.runtime.MediaRightsConsentAuthority rightsConsentAdministration = null;
        MediaTranscriptStore transcriptStore = null;
        MediaSemanticRedactionRuntime semanticRedaction = null;
        MediaLifecyclePublisher lifecyclePublisher = null;
        MediaNativeLifecycleFeedService nativeLifecycleFeed = null;
        MediaSharedPolicyRuntime sharedPolicyRuntime = null;
        MediaJobWorkloadDelegation workloadDelegation = null;
        MediaRuntime runtime = null;
        List<MediaProcessingProvider> processing = new ArrayList<>();
        List<MediaStreamingProvider> streaming = new ArrayList<>();
        List<MediaConsentAuthority> consentAuthorities = new ArrayList<>();
        List<MediaSourceAuthorizationContracts.Authority> sourceAuthorizationAuthorities = new ArrayList<>();
        List<MediaTranscriptStore> transcriptStores = new ArrayList<>();
        List<MediaLifecycleOutboxSource> lifecycleOutboxSources = new ArrayList<>();
        try {
            sharedPolicyRuntime = MediaSharedPolicyRuntime.compose(environment).orElse(null);
            List<MediaArtifactStore> artifactStores = loadUnique(MediaArtifactStore.class, MediaArtifactStore::storeId);
            List<MediaJobStore> jobStores = loadUnique(MediaJobStore.class, MediaJobStore::storeId);
            List<MediaStreamSessionStore> streamStores = loadUnique(
                    MediaStreamSessionStore.class, MediaStreamSessionStore::storeId);
            for (MediaConsentAuthority authority : ServiceLoader.load(MediaConsentAuthority.class)) {
                register(consentAuthorities, authority, MediaConsentAuthority::authorityId);
            }
            sourceAuthorizationAuthorities.addAll(loadSourceAuthorizationAuthorities(sharedPolicyRuntime));
            transcodeProfileAuthority = loadOptionalTranscodeProfileAuthority();
            transcriptStores = loadUnique(MediaTranscriptStore.class,
                    store -> store.getClass().getName());
            lifecycleOutboxSources = loadUnique(MediaLifecycleOutboxSource.class,
                    source -> source.getClass().getName());
            for (MediaProcessingProvider provider : ServiceLoader.load(MediaProcessingProvider.class)) {
                register(processing, provider, MediaProcessingProvider::providerId);
            }
            for (MediaStreamingProvider provider : ServiceLoader.load(MediaStreamingProvider.class)) {
                register(streaming, provider, MediaStreamingProvider::providerId);
            }
            if (config.localStoresEnabled()) {
                artifactStores = append(artifactStores,
                        new LocalMediaRuntimeSupport.FileArtifactStore(config.localStorageRoot()));
                jobStores = append(jobStores, new LocalMediaRuntimeSupport.JobStore());
                streamStores = append(streamStores, new LocalMediaRuntimeSupport.StreamStore());
            }
            MediaLocalVisionComposition.providerFrom(environment).ifPresent(provider ->
                    register(processing, provider, MediaProcessingProvider::providerId));
            if ("dev".equals(config.profile()) && !config.productionLike()) {
                MediaDevGroundingDinoComposition.from(environment).ifPresent(provider ->
                        register(processing, provider, MediaProcessingProvider::providerId));
                MediaDevFfmpegTranscodeProvider.from(environment).ifPresent(provider ->
                        register(processing, provider, MediaProcessingProvider::providerId));
                MediaDevWhisperStreamProvider.from(environment).ifPresent(provider ->
                        register(streaming, provider, MediaStreamingProvider::providerId));
            }
            if (config.localProviderEnabled()) {
                register(processing, new LocalMediaRuntimeSupport.DiagnosticProcessor(),
                        MediaProcessingProvider::providerId);
                register(streaming, new LocalMediaRuntimeSupport.DiagnosticStreamingProvider(),
                        MediaStreamingProvider::providerId);
            }

            artifactStore = selectStore(artifactStores, config.artifactStoreId(),
                    config.productionLike(), "artifact");
            jobStore = selectStore(jobStores, config.jobStoreId(), config.productionLike(), "job");
            if (MediaJobWorkloadDelegation.required(environment)) {
                workloadDelegation = MediaJobWorkloadDelegation.compose(
                        environment, AuthGatewayClient.fromEnvironment(environment), Clock.systemUTC()).orElseThrow();
            }
            if (workloadDelegation != null
                    && (!jobStore.durable() || !jobStore.supportsWorkloadDelegationReferences())) {
                throw new IllegalStateException(
                        "required Shared workload delegation needs a durable job store with attempt-reference support");
            }
            String streamStoreId = canonicalOptional(environment.getOrDefault("MEDIA_STREAM_STORE_ID", ""));
            streamStore = selectStore(streamStores, streamStoreId, config.productionLike(), "stream");

            if (processing.stream().noneMatch(provider -> usableProcessingProvider(provider, config.productionLike()))) {
                throw new IllegalStateException("No ready Media processing provider is registered");
            }
            if (streaming.stream().noneMatch(provider -> usableStreamingProvider(provider, config.productionLike()))) {
                throw new IllegalStateException("No ready Media streaming provider is registered");
            }
            processing.stream()
                    .filter(provider -> usableProcessingProvider(provider, config.productionLike()))
                    .forEach(MediaProcessingProvider::verifyReady);
            streaming.stream()
                    .filter(provider -> usableStreamingProvider(provider, config.productionLike()))
                    .forEach(MediaStreamingProvider::verifyReady);

            boolean externalProcessingReady = processing.stream()
                    .anyMatch(p -> usableProcessingProvider(p, config.productionLike())
                            && p.processingBoundary() == ProcessingBoundary.EXTERNAL)
                    || streaming.stream()
                    .anyMatch(p -> usableStreamingProvider(p, config.productionLike())
                            && p.processingBoundary() == ProcessingBoundary.EXTERNAL);
            consentAuthority = selectConsentAuthority(
                    consentAuthorities,
                    canonicalOptional(environment.getOrDefault("MEDIA_CONSENT_AUTHORITY_ID", "")),
                    config.productionLike(),
                    externalProcessingReady);
            selectedSourceAuthorizationAuthority = selectOptionalSourceAuthorizationAuthority(
                    sourceAuthorizationAuthorities,
                    canonicalOptional(environment.getOrDefault("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "")));
            // The selected source-rights/policy authority is gated by the rights and consent attestation
            // authority: production-like profiles without a resolver fail closed (UNAVAILABLE).
            MediaRightsConsentComposition.Composed rights = MediaRightsConsentComposition.compose(
                    selectedSourceAuthorizationAuthority, environment, config.productionLike(), Clock.systemUTC());
            sourceAuthorizationAuthority = rights.authority();
            rightsConsentAdministration = rights.administration().orElse(null);
            transcriptStore = selectOptionalTranscriptStore(transcriptStores);
            semanticRedaction = MediaSemanticRedactionRuntime.compose(
                    environment, config.productionLike(), config.jobTimeout());
            lifecyclePublisher = MediaLifecyclePublisher.compose(
                    environment, config.productionLike(), config.eventPlaneEnabled());
            nativeLifecycleFeed = MediaNativeLifecycleFeedService.compose(environment,
                    sharedPolicyRuntime == null ? null : sharedPolicyRuntime.engine(),
                    sharedPolicyRuntime == null ? "" : sharedPolicyRuntime.policyVersion());

            // ServiceLoader instantiates every registered candidate and some
            // implementations own resources at construction (e.g., a shared
            // provider-state reference). Candidates not selected must be closed
            // here — the failure path below already does the same.
            closeUnselected(artifactStores, artifactStore);
            closeUnselected(jobStores, jobStore);
            closeUnselected(streamStores, streamStore);
            closeUnselected(consentAuthorities, consentAuthority);
            closeUnselected(sourceAuthorizationAuthorities, selectedSourceAuthorizationAuthority);
            // The profile owner is an optional capability. No installed owner keeps only canonical transcode
            // admission closed and does not prevent unrelated Media surfaces from starting.
            closeUnselected(transcriptStores, transcriptStore);

            runtime = new MediaRuntime(
                    config, artifactStore, jobStore, streamStore, consentAuthority, semanticRedaction,
                    lifecyclePublisher, processing, streaming, lifecycleOutboxSources,
                    sourceAuthorizationAuthority, transcriptStore, Clock.systemUTC(), rightsConsentAdministration,
                    nativeLifecycleFeed, sharedPolicyRuntime, transcodeProfileAuthority, workloadDelegation,
                    MediaMultimodalComposition.authorityFrom(environment).orElse(null), languageQualifications);
            requireCoreExecutionReadiness(runtime);
            runtime.configureNativeLifecycleSubscriber(environment);
            runtime.configureGrpcCapture(environment);
            return runtime;
        } catch (RuntimeException failure) {
            if (runtime != null) {
                safeClose(runtime, failure);
                throw failure;
            }
            safeClose(nativeLifecycleFeed, failure);
            safeClose(lifecyclePublisher, failure);
            safeClose(semanticRedaction, failure);
            safeClose(sourceAuthorizationAuthority != null
                    ? sourceAuthorizationAuthority : selectedSourceAuthorizationAuthority, failure);
            safeClose(transcodeProfileAuthority, failure);
            safeClose(transcriptStore, failure);
            streaming.forEach(provider -> safeClose(provider, failure));
            processing.forEach(provider -> safeClose(provider, failure));
            consentAuthorities.forEach(authority -> safeClose(authority, failure));
            for (MediaSourceAuthorizationContracts.Authority authority : sourceAuthorizationAuthorities) {
                if (authority != selectedSourceAuthorizationAuthority) safeClose(authority, failure);
            }
            for (MediaTranscriptStore store : transcriptStores) {
                if (store != transcriptStore) safeClose(store, failure);
            }
            lifecycleOutboxSources.forEach(source -> safeClose(source, failure));
            safeClose(streamStore, failure);
            safeClose(jobStore, failure);
            safeClose(artifactStore, failure);
            safeClose(sharedPolicyRuntime, failure);
            throw failure;
        }
    }

    /** @deprecated Upload creation without a caller-provided idempotency key is unsafe and fails closed. */
    @Deprecated
    public UploadSession beginUpload(UploadRequest request) {
        throw new IllegalArgumentException("Idempotency-Key is required to begin a Media upload");
    }

    public UploadSession beginUpload(UploadRequest request, String idempotencyKey) {
        ensureOpen();
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "authenticated Media identity is required to create an upload");
        }
        return beginUploadInternal(request, idempotencyKey, UUID.randomUUID().toString());
    }

    private UploadSession beginUploadInternal(UploadRequest request, String idempotencyKey) {
        return beginUploadInternal(request, idempotencyKey, UUID.randomUUID().toString());
    }

    private UploadSession beginUploadInternal(
            UploadRequest request, String idempotencyKey, String originCorrelationId) {
        return beginUploadInternal(request, idempotencyKey, originCorrelationId, false);
    }

    private UploadSession beginUploadInternal(
            UploadRequest request, String idempotencyKey, String originCorrelationId, boolean deliveryPackage) {
        return beginUploadInternal(request, idempotencyKey, originCorrelationId, deliveryPackage, null);
    }

    private UploadSession beginUploadInternal(
            UploadRequest request, String idempotencyKey, String originCorrelationId,
            boolean deliveryPackage, String workspaceId) {
        return beginUploadInternalWithDisposition(
                request, idempotencyKey, originCorrelationId, deliveryPackage, workspaceId).session();
    }

    private MediaRuntimeContracts.UploadBeginResult beginUploadInternalWithDisposition(
            UploadRequest request, String idempotencyKey, String originCorrelationId,
            boolean deliveryPackage, String workspaceId) {
        return beginUploadInternalWithDisposition(request, idempotencyKey, originCorrelationId,
                deliveryPackage, workspaceId, null);
    }

    private MediaRuntimeContracts.UploadBeginResult beginUploadInternalWithDisposition(
            UploadRequest request, String idempotencyKey, String originCorrelationId,
            boolean deliveryPackage, String workspaceId, MediaOperationDeadline deadline) {
        requireIdempotencyKey(idempotencyKey);
        if (idempotencyKey.strip().startsWith("mm-result:") || isCrossModalOutput(request.metadata())) {
            throw new IllegalArgumentException("Cross-modal registration requires the parent dispatch");
        }
        if (idempotencyKey.startsWith("recorder-render-output:")
                || idempotencyKey.startsWith("recorder-render-companion:")
                || RECORDER_OUTPUT_SCHEMA.equals(request.metadata().get("renderSchema"))) {
            throw new IllegalArgumentException("Recorder output registration is internal to the render job");
        }
        if (idempotencyKey.strip().startsWith("dev-live:") || isLiveSessionOutput(request.metadata())) {
            throw new IllegalArgumentException("Live-session output registration is internal to the session");
        }
        originCorrelationId = requireOriginCorrelationId(originCorrelationId);
        if (request.expectedSizeBytes() > config.maximumArtifactBytes()) {
            throw new IllegalArgumentException(
                    "Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
        }
        if (deadline != null) deadline.requireRemainingNanos();
        var begin = deadline != null
                ? artifactStore.beginWithLifecycleIntent(request, idempotencyKey,
                        acceptedEventClassification(request.classification()), originCorrelationId, workspaceId, deadline)
                : deliveryPackage
                ? artifactStore.beginDeliveryPackage(
                        request, idempotencyKey, acceptedEventClassification(request.classification()),
                        originCorrelationId, workspaceId)
                : artifactStore.supportsAtomicUploadStartedLifecycleEvent()
                ? artifactStore.beginWithLifecycleIntent(
                        request, idempotencyKey, acceptedEventClassification(request.classification()),
                        originCorrelationId, workspaceId)
                : artifactStore.beginWithDisposition(request, idempotencyKey, workspaceId);
        UploadSession session = begin.session();
        audit.info("MEDIA_UPLOAD_STARTED tenantId={} uploadId={} contentType={} expectedSize={} classification={}",
                request.tenantId(), session.uploadId(), request.contentType(), request.expectedSizeBytes(),
                request.classification());
        return begin;
    }

    private static boolean isCrossModalOutput(Map<String, Object> metadata) {
        return "media.multimodal.result-content.cross-modal.v1".equals(metadata.get("contentSchemaRef"));
    }

    private static void requireIdempotencyKey(String value) {
        if (value == null || value.isBlank() || value.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key must contain between 1 and 255 characters");
        }
    }

    private static String requireOriginCorrelationId(String value) {
        if (value == null || value.isBlank() || value.length() > 255
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Media upload origin correlation must be bounded and nonblank");
        }
        return value.trim();
    }

    public UploadSession appendChunk(String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes) {
        ensureOpen();
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "authenticated Media identity is required to append an upload chunk");
        }
        requirePublicUpload(tenantId, principalId, uploadId);
        return appendChunkInternal(tenantId, principalId, uploadId, chunkIndex, bytes);
    }

    private UploadSession appendChunkInternal(
            String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes) {
        return appendChunkInternal(tenantId, principalId, uploadId, chunkIndex, bytes, null);
    }

    private UploadSession appendChunkInternal(
            String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes,
            MediaOperationDeadline deadline) {
        requirePrincipal(principalId);
        if (chunkIndex < 0) throw new IllegalArgumentException("chunkIndex must not be negative");
        if (bytes == null || bytes.length == 0 || bytes.length > config.maximumChunkBytes()) {
            throw new IllegalArgumentException(
                    "Chunk must contain between 1 and " + config.maximumChunkBytes() + " bytes");
        }
        return deadline == null
                ? artifactStore.append(tenantId, principalId, uploadId, chunkIndex, bytes, config.maximumArtifactBytes())
                : artifactStore.append(tenantId, principalId, uploadId, chunkIndex, bytes,
                        config.maximumArtifactBytes(), deadline);
    }

    /** @deprecated Principal-less upload mutation cannot prove ownership and always fails closed. */
    @Deprecated
    public UploadSession appendChunk(String tenantId, String uploadId, int chunkIndex, byte[] bytes) {
        throw new SecurityException("Authenticated principal is required to append an upload");
    }

    public MediaArtifact completeUpload(String tenantId, String principalId, String uploadId) {
        ensureOpen();
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "authenticated Media identity is required to finalize an upload");
        }
        return completeUploadInternal(tenantId, principalId, uploadId);
    }

    List<MediaArtifact> completeLiveSessionOutputs(
            String principalId, String sessionId, String wavUploadId, String indexUploadId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds) {
        ensureOpen();
        if (config.productionLike()) throw new SecurityException("live-session publication is DEV_ONLY");
        requirePrincipal(principalId);
        return artifactStore.completeLiveSessionOutputs(principalId, sessionId, wavUploadId, indexUploadId, consent, attestationIds);
    }

    List<MediaArtifact> completeLiveSessionOutputs(
            MediaDevLiveSessionRuntime.OutputParent capability, String principalId, String sessionId,
            String wavUploadId, String indexUploadId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent,
            List<String> attestationIds) {
        ensureOpen();
        if (config.productionLike()) throw new SecurityException("live-session publication is DEV_ONLY");
        requirePrincipal(principalId);
        if (capability == null) throw new SecurityException("Live-session output parent capability is required");
        LiveSessionOutputParent source = capability.owner.validatedOutputParent(
                capability, principalId, sessionId, consent, null);
        String workspaceId = artifactWorkspaceId(source.tenantId(), source.principalId(),
                source.consentArtifactId(), source.consentArtifactVersionId()).orElse(null);
        LiveSessionOutputParent parent = capability.owner.validatedOutputParent(
                capability, principalId, sessionId, consent, workspaceId);
        return artifactStore.completeLiveSessionOutputs(parent, wavUploadId, indexUploadId, consent, attestationIds);
    }

    String stageLiveSessionOutput(UploadRequest request, String idempotencyKey, String sessionId, byte[] bytes) {
        ensureOpen();
        if (config.productionLike()) throw new SecurityException("live-session publication is DEV_ONLY");
        requireIdempotencyKey(idempotencyKey);
        if (!isLiveSessionOutput(request.metadata()) || !sessionId.equals(request.metadata().get("sessionId"))
                || bytes.length != request.expectedSizeBytes() || bytes.length > config.maximumArtifactBytes()) {
            throw new IllegalArgumentException("Live-session staging requires bounded, exact session output bytes");
        }
        stream(request.tenantId(), request.principalId(), sessionId)
                .orElseThrow(() -> new SecurityException("Live-session output has no authenticated parent session"));
        String workspaceId = streamStore.lifecycleWorkspaceId(request.tenantId(), sessionId).orElse(null);
        var staged = artifactStore.beginLiveSessionOutput(request, idempotencyKey,
                acceptedEventClassification(request.classification()), requireOriginCorrelationId(sessionId),
                workspaceId).session();
        return resumeLiveSessionOutput(request, bytes, staged);
    }

    String stageLiveSessionOutput(UploadRequest request, String idempotencyKey,
                                  MediaDevLiveSessionRuntime.OutputParent capability, byte[] bytes) {
        ensureOpen();
        if (config.productionLike()) throw new SecurityException("live-session publication is DEV_ONLY");
        requireIdempotencyKey(idempotencyKey);
        if (capability == null) throw new SecurityException("Live-session output parent capability is required");
        if (bytes == null || !isLiveSessionOutput(request.metadata())
                || bytes.length != request.expectedSizeBytes() || bytes.length > config.maximumArtifactBytes()) {
            throw new IllegalArgumentException("Live-session staging requires bounded, exact session output bytes");
        }
        LiveSessionOutputParent source = capability.owner.validatedOutputParent(capability, request, null);
        String workspaceId = artifactWorkspaceId(source.tenantId(), source.principalId(),
                source.consentArtifactId(), source.consentArtifactVersionId()).orElse(null);
        LiveSessionOutputParent parent = capability.owner.validatedOutputParent(capability, request, workspaceId);
        if (!parent.sessionId().equals(request.metadata().get("sessionId"))) {
            throw new SecurityException("Live-session output session does not match its owner capability");
        }
        var staged = artifactStore.beginLiveSessionOutput(request, idempotencyKey,
                acceptedEventClassification(request.classification()), requireOriginCorrelationId(parent.sessionId()),
                parent).session();
        return resumeLiveSessionOutput(request, bytes, staged);
    }

    private String resumeLiveSessionOutput(UploadRequest request, byte[] bytes, UploadSession staged) {
        if (staged.status() == UploadStatus.OPEN) {
            if (!staged.tenantId().equals(request.tenantId()) || !staged.principalId().equals(request.principalId())
                    || staged.expectedSizeBytes() != bytes.length
                    || !staged.expectedSha256().equals(request.expectedSha256())
                    || staged.bytesReceived() > bytes.length
                    || (staged.bytesReceived() == 0) != (staged.nextChunkIndex() == 0)) {
                throw new IllegalStateException("Live-session staging checkpoint does not match the exact output");
            }
            int chunkSize = Math.max(1, config.maximumChunkBytes());
            for (int offset = Math.toIntExact(staged.bytesReceived()), index = staged.nextChunkIndex();
                 offset < bytes.length; index = Math.incrementExact(index)) {
                int end = offset + Math.min(chunkSize, bytes.length - offset);
                var observed = appendChunkInternal(request.tenantId(), request.principalId(), staged.uploadId(), index,
                        java.util.Arrays.copyOfRange(bytes, offset, end));
                if (!staged.uploadId().equals(observed.uploadId()) || observed.status() != UploadStatus.OPEN
                        || observed.bytesReceived() != end || observed.nextChunkIndex() != (long) index + 1) {
                    throw new IllegalStateException("Live-session staging did not acknowledge the expected prefix");
                }
                offset = Math.toIntExact(observed.bytesReceived());
            }
        }
        return staged.uploadId();
    }

    private static boolean isLiveSessionOutput(Map<String, Object> metadata) {
        return "live-session-output".equals(metadata.get("purpose"))
                || MediaDevLiveSessionRuntime.SCHEMA.equals(metadata.get("liveSessionSchema"));
    }

    private MediaArtifact completeUploadInternal(String tenantId, String principalId, String uploadId) {
        UploadSession upload = requirePublicUpload(tenantId, principalId, uploadId);
        if (upload.status() != UploadStatus.COMPLETED
                && upload.expectedSizeBytes() > config.maximumArtifactBytes()) {
            throw new IllegalArgumentException("Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
        }
        MediaArtifact artifact = artifactStore.supportsAtomicArtifactCompletedLifecycleEvent()
                ? artifactStore.completeWithLifecycleIntent(
                        tenantId, principalId, uploadId, acceptedEventClassification(upload.classification())).artifact()
                : artifactStore.completeWithDisposition(tenantId, principalId, uploadId).artifact();
        if (!upload.tenantId().equals(artifact.tenantId()) || !upload.principalId().equals(artifact.principalId())
                || upload.expectedSizeBytes() != artifact.sizeBytes() || !upload.expectedSha256().equals(artifact.sha256())) {
            throw new IllegalStateException("Completed upload does not bind the accepted owner, byte length and SHA-256");
        }
        audit.info("MEDIA_UPLOAD_COMPLETED tenantId={} uploadId={} artifactId={} size={} sha256={} classification={}",
                tenantId, uploadId, artifact.artifactId(), artifact.sizeBytes(), artifact.sha256(),
                artifact.classification());
        registerCatalogMatchedLicense(artifact);
        return artifact;
    }

    private MediaArtifact completeUploadInternal(String tenantId, String principalId, String uploadId,
                                                  MediaOperationDeadline deadline) {
        UploadSession upload = requirePublicUpload(tenantId, principalId, uploadId, deadline);
        if (upload.status() != UploadStatus.COMPLETED
                && upload.expectedSizeBytes() > config.maximumArtifactBytes()) {
            throw new IllegalArgumentException("Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
        }
        MediaArtifact artifact = artifactStore.supportsAtomicArtifactCompletedLifecycleEvent()
                ? artifactStore.completeWithLifecycleIntent(tenantId, principalId, uploadId,
                        acceptedEventClassification(upload.classification()), deadline).artifact()
                : artifactStore.completeWithDisposition(tenantId, principalId, uploadId, deadline).artifact();
        if (!upload.tenantId().equals(artifact.tenantId()) || !upload.principalId().equals(artifact.principalId())
                || upload.expectedSizeBytes() != artifact.sizeBytes() || !upload.expectedSha256().equals(artifact.sha256())) {
            throw new IllegalStateException("Completed upload does not bind the accepted owner, byte length and SHA-256");
        }
        audit.info("MEDIA_UPLOAD_COMPLETED tenantId={} uploadId={} artifactId={} size={} sha256={} classification={}",
                tenantId, uploadId, artifact.artifactId(), artifact.sizeBytes(), artifact.sha256(),
                artifact.classification());
        registerCatalogMatchedLicense(artifact);
        return artifact;
    }

    private void registerCatalogMatchedLicense(MediaArtifact completedArtifact) {
        MediaVerifiedLicenseIngestion ingestion = verifiedLicenseIngestion;
        if (ingestion != null) ingestion.registerCompletedUpload(completedArtifact);
    }

    void configureVerifiedLicenseIngestion(Map<String, String> environment,
                                           com.ghatana.media.runtime.MediaRightsConsentAuthority devRightsAuthority) {
        com.ghatana.media.runtime.MediaRightsConsentAuthority authority = rightsConsentAdministration != null
                ? rightsConsentAdministration : devRightsAuthority;
        verifiedLicenseIngestion = MediaVerifiedLicenseIngestion.compose(
                environment, this, authority, clock).orElse(null);
    }

    MediaVerifiedLicenseIngestion.RevocationResult revokeProductVerifiedLicense(
            com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity revoker,
            String attestationId, String catalogEntryId, String artifactId, String artifactVersionId, String reason) {
        MediaVerifiedLicenseIngestion ingestion = verifiedLicenseIngestion;
        if (ingestion == null) {
            throw new MediaVerifiedLicenseIngestion.RevocationException(
                    MediaVerifiedLicenseIngestion.RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        return ingestion.revokeProductLicense(
                revoker, attestationId, catalogEntryId, artifactId, artifactVersionId, reason);
    }

    /** @deprecated Principal-less upload mutation cannot prove ownership and always fails closed. */
    @Deprecated
    public MediaArtifact completeUpload(String tenantId, String uploadId) {
        throw new SecurityException("Authenticated principal is required to finalize an upload");
    }

    @Override
    public UploadSession beginUpload(
            UploadRequest request, String idempotencyKey,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return beginUpload(request, idempotencyKey, authenticated, UUID.randomUUID().toString());
    }

    UploadSession beginUpload(
            UploadRequest request, String idempotencyKey,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String originCorrelationId) {
        return beginUpload(request, idempotencyKey, authenticated, originCorrelationId, null);
    }

    UploadSession beginUpload(
            UploadRequest request, String idempotencyKey,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String originCorrelationId, String workspaceId) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException(
                    "Media upload request does not match the authenticated principal");
        }
        ensureOpen();
        return beginUploadInternal(request, idempotencyKey, originCorrelationId, false, workspaceId);
    }

    UploadSession beginUpload(UploadRequest request, String idempotencyKey,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String originCorrelationId, String workspaceId, MediaOperationDeadline deadline) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        java.util.Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException("Media upload request does not match the authenticated principal");
        }
        ensureOpen();
        return beginUploadInternalWithDisposition(request, idempotencyKey, originCorrelationId,
                false, workspaceId, deadline).session();
    }

    @Override
    public UploadSession appendUploadChunk(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String uploadId, int chunkIndex, byte[] bytes) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        ensureOpen();
        requirePublicUpload(authenticated.tenantId(), authenticated.principalId(), uploadId);
        return appendChunkInternal(authenticated.tenantId(), authenticated.principalId(), uploadId,
                chunkIndex, bytes);
    }

    UploadSession appendUploadChunk(MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String uploadId, int chunkIndex, byte[] bytes, MediaOperationDeadline deadline) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        java.util.Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        ensureOpen();
        requirePublicUpload(authenticated.tenantId(), authenticated.principalId(), uploadId, deadline);
        return appendChunkInternal(authenticated.tenantId(), authenticated.principalId(), uploadId,
                chunkIndex, bytes, deadline);
    }

    @Override
    public MediaArtifact completeUpload(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, String uploadId) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        ensureOpen();
        return completeUploadInternal(authenticated.tenantId(), authenticated.principalId(), uploadId);
    }

    MediaArtifact completeUpload(MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String uploadId, MediaOperationDeadline deadline) {
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        java.util.Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        ensureOpen();
        return completeUploadInternal(authenticated.tenantId(), authenticated.principalId(), uploadId, deadline);
    }

    /** @deprecated A tenant-scoped upload read is insufficient where sessions belong to principals. */
    @Deprecated
    public Optional<UploadSession> upload(String tenantId, String uploadId) {
        throw new SecurityException("Authenticated principal is required to read a Media upload");
    }

    public Optional<UploadSession> upload(String tenantId, String principalId, String uploadId) {
        ensureOpen();
        requirePrincipal(principalId);
        return artifactStore.upload(tenantId, uploadId)
                .filter(session -> session.tenantId().equals(tenantId) && session.uploadId().equals(uploadId)
                        && session.principalId().equals(principalId))
                .filter(session -> !RECORDER_OUTPUT_SCHEMA.equals(session.metadata().get("renderSchema")))
                .filter(session -> !isLiveSessionOutput(session.metadata()))
                .filter(session -> !isCrossModalOutput(session.metadata()));
    }

    Optional<UploadSession> upload(String tenantId, String principalId, String uploadId,
                                   MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        deadline.requireRemainingNanos();
        return artifactStore.upload(tenantId, uploadId, deadline)
                .filter(session -> session.tenantId().equals(tenantId) && session.uploadId().equals(uploadId)
                        && session.principalId().equals(principalId))
                .filter(session -> !RECORDER_OUTPUT_SCHEMA.equals(session.metadata().get("renderSchema")))
                .filter(session -> !isLiveSessionOutput(session.metadata()))
                .filter(session -> !isCrossModalOutput(session.metadata()));
    }

    /** Reads immutable workspace attribution for one authenticated principal's persisted upload session. */
    public Optional<String> uploadWorkspaceId(String tenantId, String principalId, String uploadId) {
        ensureOpen();
        requirePrincipal(principalId);
        return artifactStore.lifecycleWorkspaceId(tenantId, principalId, uploadId);
    }

    Optional<String> uploadWorkspaceId(String tenantId, String principalId, String uploadId,
                                       MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        deadline.requireRemainingNanos();
        return artifactStore.lifecycleWorkspaceId(tenantId, principalId, uploadId, deadline);
    }

    private UploadSession requirePublicUpload(String tenantId, String principalId, String uploadId) {
        return upload(tenantId, principalId, uploadId)
                .orElseThrow(() -> new IllegalArgumentException("Media upload not found: " + uploadId));
    }

    private UploadSession requirePublicUpload(String tenantId, String principalId, String uploadId,
                                               MediaOperationDeadline deadline) {
        return upload(tenantId, principalId, uploadId, deadline)
                .orElseThrow(() -> new IllegalArgumentException("Media upload not found: " + uploadId));
    }

    /** @deprecated A tenant-scoped artifact read is insufficient where artifacts belong to principals. */
    @Deprecated
    public Optional<MediaArtifact> artifact(String tenantId, String artifactId) {
        throw new SecurityException("Authenticated principal is required to read a Media artifact");
    }

    @Override
    public Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId) {
        ensureOpen();
        requirePrincipal(principalId);
        return artifactStore.artifact(tenantId, artifactId)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.principalId().equals(principalId)
                        && value.artifactId().equals(artifactId))
                .filter(this::recorderOutputPublished);
    }

    Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId,
                                    MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        deadline.requireRemainingNanos();
        MediaArtifact found = artifactStore.artifact(tenantId, artifactId, deadline)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.principalId().equals(principalId)
                        && value.artifactId().equals(artifactId))
                .orElse(null);
        deadline.requireRemainingNanos();
        if (found != null && isRecorderOutput(found)) {
            throw new UnsupportedOperationException("Deadline-bound recorder artifact publication read is not supported");
        }
        return Optional.ofNullable(found);
    }

    /** Reads metadata only for one exact opaque artifact version in the authenticated owner scope. */
    public Optional<MediaArtifact> artifact(String tenantId, String principalId,
                                           MediaArtifactVersionReference reference) {
        ensureOpen();
        requirePrincipal(principalId);
        java.util.Objects.requireNonNull(reference, "reference");
        return artifactStore.artifact(tenantId, reference)
                .filter(value -> value.tenantId().equals(tenantId)
                        && reference.artifactId().equals(value.artifactId())
                        && reference.versionId().equals(value.versionId())
                        && value.principalId().equals(principalId))
                .filter(this::recorderOutputPublished);
    }

    Optional<MediaArtifact> artifact(String tenantId, String principalId, MediaArtifactVersionReference reference,
                                     MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        Objects.requireNonNull(reference, "reference");
        deadline.requireRemainingNanos();
        MediaArtifact found = artifactStore.artifact(tenantId, reference, deadline)
                .filter(value -> value.tenantId().equals(tenantId)
                        && reference.artifactId().equals(value.artifactId())
                        && reference.versionId().equals(value.versionId())
                        && value.principalId().equals(principalId))
                .orElse(null);
        deadline.requireRemainingNanos();
        if (found != null && isRecorderOutput(found)) {
            throw new UnsupportedOperationException(
                    "Deadline-bound recorder artifact publication read is not supported");
        }
        return Optional.ofNullable(found);
    }

    /** Exact artifact and immutable workspace binding used only after the license-registrar OIDC gate. */
    record VerifiedLicenseArtifactBinding(MediaArtifact artifact, String workspaceId) { }

    Optional<VerifiedLicenseArtifactBinding> verifiedLicenseArtifact(
            String tenantId, String artifactId, String artifactVersionId) {
        ensureOpen();
        MediaArtifactVersionReference reference = new MediaArtifactVersionReference(artifactId, artifactVersionId);
        Optional<MediaArtifact> found = artifactStore.artifact(tenantId, reference)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.artifactId().equals(artifactId)
                        && value.versionId().equals(artifactVersionId)
                        && value.expiresAt().isAfter(clock.instant()))
                .filter(this::recorderOutputPublished);
        if (found.isEmpty()) return Optional.empty();
        MediaArtifact artifact = found.orElseThrow();
        Optional<String> workspace = artifactStore.lifecycleWorkspaceId(
                tenantId, artifact.principalId(), artifactId, artifactVersionId);
        if (workspace.isEmpty() || workspace.orElseThrow().isBlank()) return Optional.empty();
        return Optional.of(new VerifiedLicenseArtifactBinding(artifact, workspace.orElseThrow()));
    }

    /** Reads the authenticated owner's exact digest-selected immutable source version. */
    public Optional<MediaArtifact> artifact(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion) {
        ensureOpen();
        requirePrincipal(principalId);
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        return artifactStore.artifact(tenantId, artifactId, expectedVersion)
                .filter(value -> value.tenantId().equals(tenantId) && value.principalId().equals(principalId)
                        && value.artifactId().equals(artifactId) && value.version().equals(expectedVersion))
                .filter(this::recorderOutputPublished);
    }

    Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId,
            ArtifactVersion expectedVersion, MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        Objects.requireNonNull(expectedVersion, "expectedVersion");
        deadline.requireRemainingNanos();
        MediaArtifact found = artifactStore.artifact(tenantId, artifactId, expectedVersion, deadline)
                .filter(value -> value.principalId().equals(principalId))
                .orElse(null);
        deadline.requireRemainingNanos();
        if (found != null && isRecorderOutput(found)) {
            throw new UnsupportedOperationException(
                    "Deadline-bound recorder artifact publication read is not supported");
        }
        return Optional.ofNullable(found);
    }

    /** Reads immutable workspace attribution for one exact artifact version and authenticated principal. */
    public Optional<String> artifactWorkspaceId(
            String tenantId, String principalId, String artifactId, String artifactVersionId) {
        ensureOpen();
        requirePrincipal(principalId);
        return artifactStore.lifecycleWorkspaceId(tenantId, principalId, artifactId, artifactVersionId);
    }

    Optional<String> artifactWorkspaceId(String tenantId, String principalId, String artifactId,
            String artifactVersionId, MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        deadline.requireRemainingNanos();
        return artifactStore.lifecycleWorkspaceId(tenantId, principalId, artifactId, artifactVersionId, deadline);
    }

    /** Owner/workspace-scoped immutable upload commit receipt for a registered creative output. */
    Optional<MediaRuntimeContracts.UploadReceipt> creativeUploadReceipt(
            String tenantId, String principalId, String workspaceId, String idempotencyKey) {
        ensureOpen();
        requirePrincipal(principalId);
        if (workspaceId == null || workspaceId.isBlank() || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("creative upload receipt requires owner, workspace and idempotency key");
        }
        final Optional<MediaRuntimeContracts.UploadReceipt> receipt;
        try {
            receipt = artifactStore.findUploadReceipt(tenantId, principalId, idempotencyKey);
        } catch (UnsupportedOperationException unsupported) {
            return Optional.empty();
        }
        return scopedCreativeReceipt(tenantId, principalId, workspaceId, idempotencyKey, receipt, null);
    }

    Optional<MediaRuntimeContracts.UploadReceipt> creativeUploadReceipt(
            String tenantId, String principalId, String workspaceId, String idempotencyKey,
            MediaOperationDeadline deadline) {
        ensureOpen();
        requirePrincipal(principalId);
        Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        if (workspaceId == null || workspaceId.isBlank() || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("creative upload receipt requires owner, workspace and idempotency key");
        }
        var receipt = artifactStore.findUploadReceipt(tenantId, principalId, idempotencyKey, deadline);
        deadline.requireRemainingNanos();
        return scopedCreativeReceipt(tenantId, principalId, workspaceId, idempotencyKey, receipt, deadline);
    }

    private Optional<MediaRuntimeContracts.UploadReceipt> scopedCreativeReceipt(
            String tenantId, String principalId, String workspaceId, String idempotencyKey,
            Optional<MediaRuntimeContracts.UploadReceipt> receipt, MediaOperationDeadline deadline) {
        if (receipt.isEmpty()) return Optional.empty();
        var value = receipt.get();
        var session = value.session();
        if (!session.tenantId().equals(tenantId) || !session.principalId().equals(principalId)
                || !value.idempotencyKey().equals(idempotencyKey) || session.status() != UploadStatus.COMPLETED) {
            return Optional.empty();
        }
        // UploadReceipt validates the completed artifact's identity, bytes and owner. Both
        // independently recorded workspace bindings must also agree, even on replay.
        var artifact = value.artifact().orElseThrow();
        var artifactWorkspace = deadline == null
                ? artifactStore.lifecycleWorkspaceId(tenantId, principalId, artifact.artifactId(), artifact.versionId())
                : artifactStore.lifecycleWorkspaceId(tenantId, principalId, artifact.artifactId(), artifact.versionId(), deadline);
        if (deadline != null) deadline.requireRemainingNanos();
        if (artifactWorkspace.filter(workspaceId::equals).isEmpty()) return Optional.empty();
        var uploadWorkspace = deadline == null
                ? artifactStore.lifecycleWorkspaceId(tenantId, principalId, session.uploadId())
                : artifactStore.lifecycleWorkspaceId(tenantId, principalId, session.uploadId(), deadline);
        if (deadline != null) deadline.requireRemainingNanos();
        return uploadWorkspace.filter(workspaceId::equals).isPresent() ? receipt : Optional.empty();
    }

    WorkspaceBoundSourceUse authorizeProjectRenderSourceUse(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaArtifact source,
            String workspaceId,
            String projectId,
            String expectedHeadRevisionId,
            String projectRevisionId,
            String timelineId,
            String timelineSemanticVersionId) {
        ensureOpen();
        Objects.requireNonNull(authenticated, "authenticated");
        Objects.requireNonNull(source, "source");
        if (!authenticated.tenantId().equals(source.tenantId())
                || !authenticated.principalId().equals(source.principalId())) {
            throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        final String sourceWorkspaceId;
        try {
            sourceWorkspaceId = artifactWorkspaceId(source.tenantId(), source.principalId(),
                    source.artifactId(), source.versionId()).filter(value -> !value.isBlank())
                    .orElseThrow(() -> new SourceUseAuthorizationException(
                            MediaSourceAuthorizationContracts.Status.UNAVAILABLE));
        } catch (SourceUseAuthorizationException refused) {
            throw refused;
        } catch (RuntimeException unavailable) {
            throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        var binding = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                sourceWorkspaceId, workspaceId, projectId, expectedHeadRevisionId, projectRevisionId,
                timelineId, timelineSemanticVersionId);
        var request = new MediaSourceAuthorizationContracts.Request(
                source.tenantId(), source.principalId(), source.artifactId(), ArtifactVersion.fromSha256(source.sha256()),
                source.sha256(), MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION,
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, source.versionId(),
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, binding);
        MediaSourceAuthorizationContracts.Decision decision;
        try {
            if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
                throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            }
            decision = sourceAuthorizationAuthority.resolve(request, authenticated);
        } catch (SourceUseAuthorizationException refused) {
            throw refused;
        } catch (RuntimeException unavailable) {
            throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (decision == null || decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                || decision.evidence() == null || !decision.evidence().matches(request)
                || !decision.evidence().currentAt(clock)) {
            throw new SourceUseAuthorizationException(decision == null
                    ? MediaSourceAuthorizationContracts.Status.UNAVAILABLE
                    : decision.status() == MediaSourceAuthorizationContracts.Status.ALLOWED
                            ? MediaSourceAuthorizationContracts.Status.STALE : decision.status());
        }
        return new WorkspaceBoundSourceUse(request, decision.evidence(), authenticated);
    }

    void revalidateProjectRenderSourceUse(WorkspaceBoundSourceUse accepted) {
        ensureOpen();
        Objects.requireNonNull(accepted, "accepted");
        MediaSourceAuthorizationContracts.Decision current;
        try {
            if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
                throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            }
            current = sourceAuthorizationAuthority.revalidate(
                    accepted.request(), accepted.evidence(), accepted.authenticated());
        } catch (SourceUseAuthorizationException refused) {
            throw refused;
        } catch (RuntimeException unavailable) {
            throw new SourceUseAuthorizationException(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (current == null || current.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                || current.evidence() == null || !current.evidence().matches(accepted.request())
                || !current.evidence().currentAt(clock)
                || !current.evidence().decisionId().equals(accepted.evidence().decisionId())) {
            throw new SourceUseAuthorizationException(current == null
                    ? MediaSourceAuthorizationContracts.Status.UNAVAILABLE
                    : current.status() == MediaSourceAuthorizationContracts.Status.ALLOWED
                            ? MediaSourceAuthorizationContracts.Status.STALE : current.status());
        }
    }


    private boolean recorderOutputPublished(MediaArtifact artifact) {
        if (!isRecorderOutput(artifact)) return true;
        if (!(artifact.metadata().get("jobId") instanceof String jobId) || jobId.isBlank()) return false;
        try {
            ProcessingJob job = jobStore.find(artifact.tenantId(), jobId).orElse(null);
            if (job == null || job.status() != JobStatus.COMPLETED
                    || !artifact.principalId().equals(job.principalId())) return false;
            if (isJ18RecorderOutput(artifact)) {
                RenderSubmissionSnapshot snapshot = jobStore.findRenderSubmissionSnapshot(artifact.tenantId(), jobId)
                        .orElse(null);
                MediaJ18RenderContracts.J18MultitrackRenderResult j18Result =
                        jobStore.findJ18MultitrackRenderResult(artifact.tenantId(), jobId).orElse(null);
                return snapshot != null && j18Result != null
                        && j18ResultMatchesAcceptedSnapshot(job, snapshot, j18Result)
                        && j18ResultContainsArtifact(j18Result, artifact);
            }
            RecorderRenderResult result = jobStore.findRecorderRenderResult(artifact.tenantId(), jobId).orElse(null);
            if (result != null && recorderResultMatchesJob(job, result)) {
                return recorderResultContains(result, artifact);
            }
            return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean isRecorderOutput(MediaArtifact artifact) {
        return RECORDER_OUTPUT_SCHEMA.equals(artifact.metadata().get("renderSchema"));
    }

    private static boolean isJ18RecorderOutput(MediaArtifact artifact) {
        return isRecorderOutput(artifact)
                && MediaJ18RenderContracts.isMultitrackProfile(artifact.metadata().get("renderProfileRef"));
    }

    /** The direct HTTP download must satisfy the same current recorder disclosure decision as typed result readback. */
    boolean recorderOutputReadable(MediaArtifact artifact, AuthenticatedPrincipal reader) {
        if (reader == null || !reader.tenantId().equals(artifact.tenantId())
                || !reader.principalId().equals(artifact.principalId())
                || !(artifact.metadata().get("jobId") instanceof String jobId) || jobId.isBlank()) {
            return false;
        }
        if (isJ18RecorderOutput(artifact)) {
            J18MultitrackRenderReadback j18 = readJ18MultitrackRenderResult(jobId, reader);
            return j18.disposition() == J18MultitrackRenderReadbackDisposition.PUBLISHED
                    && j18.result().filter(result -> j18ResultContainsArtifact(result, artifact)).isPresent();
        }
        return readRecorderRenderResult(jobId, reader).result()
                .filter(result -> recorderResultContains(result, artifact)).isPresent();
    }

    /**
     * DEV_ONLY byte reads for a job-produced artifact must be bound to the exact completed job result
     * whenever Shared workload delegation is required. Owner uploads without job-output metadata retain
     * the existing artifact-read path; they are not implicitly treated as delegated job output.
     */
    boolean workloadDelegatedOutputReadable(MediaArtifact artifact, AuthenticatedPrincipal reader) {
        if (workloadDelegation == null) return true;
        if (artifact == null || reader == null || !reader.tenantId().equals(artifact.tenantId())
                || !reader.principalId().equals(artifact.principalId())) return false;

        if (isRecorderOutput(artifact)) return recorderOutputReadable(artifact, reader);

        Object derivation = artifact.metadata().get("derivation");
        boolean derivedOutput = "TEXT_TO_SPEECH".equals(derivation) || "TRANSCODE".equals(derivation);
        boolean hasJobBinding = artifact.metadata().containsKey("jobId");
        if (!derivedOutput && !hasJobBinding) return true;
        if (!(artifact.metadata().get("jobId") instanceof String jobId) || jobId.isBlank()) return false;

        try {
            ProcessingJob job = jobStore.find(reader.tenantId(), jobId).orElse(null);
            if (job == null || !job.tenantId().equals(reader.tenantId())
                    || !job.principalId().equals(reader.principalId())
                    || job.status() != JobStatus.COMPLETED || job.completedAt() == null) return false;
            requireCurrentWorkloadDelegation(job, 1);
            Object rawOutputRefs = job.result().get("outputVersionRefs");
            if (!(rawOutputRefs instanceof List<?> outputRefs)) return false;
            String exactOutputRef = MediaArtifactVersionReference.from(artifact).canonicalRef();
            return outputRefs.stream().anyMatch(exactOutputRef::equals);
        } catch (RuntimeException unavailableOrDenied) {
            return false;
        }
    }

    private static boolean recorderResultContains(RecorderRenderResult result, MediaArtifact artifact) {
        var exact = MediaArtifactVersionReference.from(artifact);
        return exact.equals(result.artifactVersionRef()) && artifact.sha256().equals(result.contentDigest())
                || result.companionArtifacts().stream().anyMatch(companion ->
                        exact.equals(companion.artifactVersionRef()) && artifact.sha256().equals(companion.contentDigest()));
    }

    private static boolean j18ResultContainsArtifact(
            MediaJ18RenderContracts.J18MultitrackRenderResult result, MediaArtifact artifact) {
        var exact = MediaArtifactVersionReference.from(artifact);
        return exact.equals(result.artifactVersionRef()) && artifact.sha256().equals(result.contentDigest())
                || result.companionArtifacts().stream().anyMatch(companion ->
                        exact.equals(companion.artifactVersionRef())
                                && artifact.sha256().equals(companion.contentDigest()));
    }

    /**
     * Truthful provider availability for a job type, evaluated with the exact
     * provider-selection rules used at submission. Never implies rights admission.
     */
    @Override
    public boolean processingReady(
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType) {
        try {
            ensureOpen();
            java.util.Objects.requireNonNull(jobType, "jobType");
            return !selectProcessingProviders(jobType, "").isEmpty();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /**
     * Effect-free source-rights probe over the same artifact, provider-selection and
     * authority path used by job admission. A missing authority, invisible or stale
     * source, or unusable provider resolves to a non-ALLOWED decision, never an
     * exception that could be mistaken for approval.
     */
    /**
     * Statement-recording rights and consent authority over the selected durable attestation store, present only
     * when {@code MEDIA_RIGHTS_AUTHORITY} selected one. Internal composition: no canonical route exposes it.
     */
    java.util.Optional<com.ghatana.media.runtime.MediaRightsConsentAuthority> rightsConsentAdministration() {
        return java.util.Optional.ofNullable(rightsConsentAdministration);
    }

    @Override
    public MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
            String tenantId,
            String principalId,
            String artifactId,
            ArtifactVersion sourceVersion,
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType,
            String purpose,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        java.util.Objects.requireNonNull(sourceVersion, "sourceVersion");
        java.util.Objects.requireNonNull(jobType, "jobType");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(tenantId)
                || !authenticated.principalId().equals(principalId)) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        MediaArtifact artifact = artifact(tenantId, principalId, artifactId, sourceVersion).orElse(null);
        if (artifact == null) {
            // A current owned head can explain a stale selector, but never authorizes it.
            return sourceAuthorizationDecision(artifact(tenantId, principalId, artifactId).isPresent()
                    ? MediaSourceAuthorizationContracts.Status.STALE
                    : MediaSourceAuthorizationContracts.Status.DENIED);
        }
        if (!artifact.version().equals(sourceVersion)
                || !artifact.expiresAt().isAfter(clock.instant())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        final MediaProcessingProvider provider;
        try {
            provider = selectProcessingProviders(jobType, "").getFirst();
        } catch (MediaCapabilityNotAdmittedException unavailable) {
            return sourceAuthorizationDecision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()
                || (config.productionLike() && !sourceAuthorizationAuthority.productionEligible())) {
            return sourceAuthorizationDecision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        MediaSourceAuthorizationContracts.Request authorizationRequest;
        try {
            authorizationRequest = new MediaSourceAuthorizationContracts.Request(
                    tenantId, principalId, artifact.artifactId(), artifact.version(),
                    artifact.sha256(), jobType.name(), purpose,
                    provider.providerId(), provider.providerVersion(),
                    provider.processingBoundary(), provider.processingRegion(),
                    provider.providerDataRetention(), artifact.versionId());
        } catch (IllegalArgumentException malformed) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            MediaSourceAuthorizationContracts.Decision decision =
                    sourceAuthorizationAuthority.resolve(authorizationRequest, authenticated);
            return decision == null
                    ? sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE)
                    : decision;
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    @Override
    public MediaSourceAuthorizationContracts.Decision resolveLocalSourceAuthorization(
            MediaSourceAuthorizationContracts.Request requested,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        java.util.Objects.requireNonNull(requested, "requested");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(requested.tenantId())
                || !authenticated.principalId().equals(requested.principalId())
                || requested.useMode() != MediaSourceAuthorizationContracts.UseMode.PROCESSING
                || requested.processingBoundary() != ProcessingBoundary.LOCAL
                || !"local".equals(requested.processingRegion())
                || requested.providerRetention() != ProviderDataRetention.NONE
                || !MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION.equals(requested.operation())
                || !MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE.equals(requested.purpose())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        final MediaArtifact artifact;
        try {
            artifact = artifact(requested.tenantId(), requested.principalId(), requested.artifactId()).orElse(null);
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (artifact == null || !artifact.expiresAt().isAfter(clock.instant())
                || !artifact.version().equals(requested.sourceVersion())
                || !artifact.sha256().equals(requested.sourceSha256())
                || !requested.sourceVersion().value().equals("sha256:" + requested.sourceSha256())
                || !requested.sourceVersionId().isBlank()
                        && !artifact.versionId().equals(requested.sourceVersionId())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()
                || (config.productionLike() && !sourceAuthorizationAuthority.productionEligible())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        final MediaSourceAuthorizationContracts.Request exact;
        try {
            exact = new MediaSourceAuthorizationContracts.Request(requested.tenantId(), requested.principalId(),
                    artifact.artifactId(), artifact.version(), artifact.sha256(), requested.operation(),
                    requested.purpose(), requested.providerId(), requested.providerVersion(),
                    ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId(),
                    MediaSourceAuthorizationContracts.UseMode.PROCESSING, null, null);
        } catch (IllegalArgumentException malformed) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            MediaSourceAuthorizationContracts.Decision decision =
                    sourceAuthorizationAuthority.resolve(exact, authenticated);
            if (decision == null) return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            if (decision.status() == MediaSourceAuthorizationContracts.Status.ALLOWED
                    && (!decision.evidence().matches(exact) || !decision.evidence().currentAt(clock))) {
                return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            return decision;
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    /**
     * Authorizes one providerless project/timeline reference to an exact immutable source version.
     * This checks source-owner rights/consent plus independent current source-READ and project-WRITE policy
     * decisions, then revalidates both immediately before the caller's timeline effect.
     */
    MediaSourceAuthorizationContracts.Decision authorizeProjectTimelineSourceReference(
            String tenantId,
            String principalId,
            MediaArtifactVersionReference exactVersion,
            MediaSourceAuthorizationContracts.ProjectReferenceBinding projectContext,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        Objects.requireNonNull(exactVersion, "exactVersion");
        Objects.requireNonNull(projectContext, "projectContext");
        Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(tenantId)
                || !authenticated.principalId().equals(principalId)) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        final MediaArtifact artifact;
        try {
            artifact = artifact(tenantId, principalId, exactVersion).orElse(null);
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (artifact == null || !artifact.versionId().equals(exactVersion.versionId())
                || !artifact.expiresAt().isAfter(clock.instant())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        final String persistedSourceWorkspace;
        try {
            persistedSourceWorkspace = artifactWorkspaceId(
                    tenantId, principalId, exactVersion.artifactId(), exactVersion.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (persistedSourceWorkspace == null || persistedSourceWorkspace.isBlank()
                || !persistedSourceWorkspace.equals(persistedSourceWorkspace.strip())
                || !persistedSourceWorkspace.equals(projectContext.sourceWorkspaceId())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        final boolean sourceAuthorityReady;
        try {
            sourceAuthorityReady = sourceAuthorizationAuthority != null && sourceAuthorizationAuthority.ready()
                    && (!config.productionLike() || sourceAuthorizationAuthority.productionEligible());
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (!sourceAuthorityReady) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        final MediaSourceAuthorizationContracts.Request request;
        try {
            request = new MediaSourceAuthorizationContracts.Request(
                    tenantId, principalId, artifact.artifactId(), artifact.version(), artifact.sha256(),
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "",
                    ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId(),
                    MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, projectContext);
        } catch (IllegalArgumentException malformed) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            MediaSourceAuthorizationContracts.Decision resolved = sourceAuthorizationAuthority.resolve(
                    request, authenticated);
            if (resolved == null || resolved.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || resolved.evidence() == null) {
                log.warn("MEDIA_PROJECT_SOURCE_REFERENCE_REFUSED stage=resolve status={}",
                        resolved == null ? "NO_DECISION" : resolved.status());
                return resolved == null
                        ? sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE)
                        : resolved;
            }
            MediaSourceAuthorizationContracts.Decision current = sourceAuthorizationAuthority.revalidate(
                    request, resolved.evidence(), authenticated);
            if (current == null || current.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || current.evidence() == null) {
                log.warn("MEDIA_PROJECT_SOURCE_REFERENCE_REFUSED stage=revalidate status={}",
                        current == null ? "NO_DECISION" : current.status());
                return current == null
                        ? sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE)
                        : current;
            }
            var evidence = current.evidence();
            if (!matchesRevalidatedProjectReference(request, resolved.evidence(), evidence, clock)) {
                log.warn("MEDIA_PROJECT_SOURCE_REFERENCE_REFUSED stage=evidence_consistency status=STALE");
                return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
            }
            return current;
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    static boolean matchesRevalidatedProjectReference(MediaSourceAuthorizationContracts.Request request,
            MediaSourceAuthorizationContracts.Evidence issued, MediaSourceAuthorizationContracts.Evidence current,
            Clock clock) {
        return current.matches(request)
                && current.decisionId().equals(issued.decisionId())
                && current.rightsDecisionId().equals(issued.rightsDecisionId())
                && current.policyDecisionId().equals(issued.policyDecisionId())
                && current.projectPolicyDecisionId().equals(issued.projectPolicyDecisionId())
                && current.policyVersion().equals(issued.policyVersion())
                && current.revocationEpoch() == issued.revocationEpoch()
                && current.currentAt(clock);
    }

    /**
     * Revalidates an already issued source decision without minting a replacement decision ID. This is used by the
     * DEV_ONLY transcript cache to prove the exact policy decision remains current across cache lookup/disclosure;
     * the expected evidence is only a lookup reference and is checked by the owner authority against durable state.
     */
    MediaSourceAuthorizationContracts.Decision revalidateSourceAuthorization(
            MediaSourceAuthorizationContracts.Request request,
            MediaSourceAuthorizationContracts.Evidence expectedEvidence,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        java.util.Objects.requireNonNull(expectedEvidence, "expectedEvidence");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())
                || !expectedEvidence.matches(request)) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        MediaArtifact source = artifact(request.tenantId(), request.principalId(), request.artifactId()).orElse(null);
        if (source == null || !source.versionId().equals(request.sourceVersionId())
                || !source.sha256().equals(request.sourceSha256()) || !source.expiresAt().isAfter(clock.instant())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        final MediaProcessingProvider provider;
        try {
            provider = selectProcessingProviders(JobType.valueOf(request.operation()), "").getFirst();
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        if (!provider.providerId().equals(request.providerId())
                || !provider.providerVersion().equals(request.providerVersion())
                || provider.processingBoundary() != request.processingBoundary()
                || !provider.processingRegion().equalsIgnoreCase(request.processingRegion())
                || provider.providerDataRetention() != request.providerRetention()) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()
                || (config.productionLike() && !sourceAuthorizationAuthority.productionEligible())) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        try {
            MediaSourceAuthorizationContracts.Decision current =
                    sourceAuthorizationAuthority.revalidate(request, expectedEvidence, authenticated);
            if (current == null || current.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || current.evidence() == null) {
                return current == null
                        ? sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE)
                        : current;
            }
            MediaSourceAuthorizationContracts.Evidence observed = current.evidence();
            if (!observed.matches(request)
                    || !observed.authorityId().equals(expectedEvidence.authorityId())
                    || !observed.decisionId().equals(expectedEvidence.decisionId())
                    || !observed.rightsDecisionId().equals(expectedEvidence.rightsDecisionId())
                    || !observed.consentDecisionId().equals(expectedEvidence.consentDecisionId())
                    || !observed.policyDecisionId().equals(expectedEvidence.policyDecisionId())
                    || !observed.policyVersion().equals(expectedEvidence.policyVersion())
                    || !observed.tenantId().equals(source.tenantId())
                    || !observed.principalId().equals(source.principalId())
                    || !observed.artifactId().equals(source.artifactId())
                    || !observed.sourceVersionId().equals(source.versionId())
                    || !observed.sourceSha256().equals(source.sha256())
                    || observed.revocationEpoch() != expectedEvidence.revocationEpoch()
                    || observed.providerRetention() != provider.providerDataRetention()
                    || !observed.currentAt(clock)) {
                return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
            }
            return current;
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    /**
     * Rechecks the recorder's exact current-use authority tuple for one source version. This uses the same operation,
     * renderer identity, boundary, region and retention values as canonical render admission; it does not accept a
     * caller-supplied digest or substitute a generic processing-provider identity.
     */
    MediaSourceAuthorizationContracts.Decision resolveRecorderSourceRights(
            AuthenticatedPrincipal authenticated, MediaArtifactVersionReference exactVersion,
            String purpose, String rendererProviderVersion) {
        ensureOpen();
        Objects.requireNonNull(authenticated, "authenticated");
        Objects.requireNonNull(exactVersion, "exactVersion");
        if (purpose == null || purpose.isBlank() || rendererProviderVersion == null || rendererProviderVersion.isBlank()) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()
                || config.productionLike() && !sourceAuthorizationAuthority.productionEligible()) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        try {
            MediaArtifact artifact = artifactStore.artifact(authenticated.tenantId(), exactVersion)
                    .filter(value -> authenticated.principalId().equals(value.principalId()))
                    .filter(value -> exactVersion.artifactId().equals(value.artifactId())
                            && exactVersion.versionId().equals(value.versionId()))
                    .filter(value -> value.expiresAt().isAfter(clock.instant()))
                    .orElse(null);
            if (artifact == null) return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
            var request = new MediaSourceAuthorizationContracts.Request(
                    authenticated.tenantId(), authenticated.principalId(), artifact.artifactId(), artifact.version(),
                    artifact.sha256(), RenderSubmissionSnapshot.OPERATION_REF, purpose,
                    MediaDevCompositeRenderRuntime.ENGINE, rendererProviderVersion,
                    ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId());
            MediaSourceAuthorizationContracts.Decision decision =
                    sourceAuthorizationAuthority.resolve(request, authenticated);
            if (decision == null) return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) return decision;
            Evidence evidence = decision.evidence();
            if (evidence == null || !evidence.matches(request) || !evidence.currentAt(clock)) {
                return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.STALE);
            }
            return decision;
        } catch (RuntimeException unavailable) {
            return sourceAuthorizationDecision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    Optional<MediaRecorderCreditRegistration.Receipt> findRecorderCreditRegistrationByTimelineSelectors(
            String tenantId, String principalId,
            MediaProjectTimelineContracts.RegisteredCreditSource selectors,
            MediaRecorderCreditRegistration.Authority authority) {
        ensureOpen();
        if (tenantId == null || principalId == null || selectors == null || authority == null) {
            return Optional.empty();
        }
        try {
            return artifactStore.findRecorderCreditRegistrationByTimelineSelectors(
                    tenantId, principalId, selectors, authority);
        } catch (UnsupportedOperationException unavailable) {
            return Optional.empty();
        }
    }

    private static MediaSourceAuthorizationContracts.Decision sourceAuthorizationDecision(
            MediaSourceAuthorizationContracts.Status status) {
        return new MediaSourceAuthorizationContracts.Decision(status, null);
    }

    /**
     * One-time composition binding: each provider that declares downstream canonical
     * child job types learns which job types are usable through other providers under
     * the same eligibility rules. Binding happens before any usable-provider gate so
     * conditional production eligibility reflects the composed set; a provider that
     * rejects the binding stays unbound and therefore ineligible.
     */
    private static void bindDelegatedProviderCapabilities(
            List<MediaProcessingProvider> providers, boolean productionLike) {
        for (MediaProcessingProvider provider : providers) {
            Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType> usable = providers.stream()
                    .filter(other -> other != provider)
                    .filter(other -> usableProcessingProvider(other, productionLike))
                    .flatMap(other -> other.capabilities().stream())
                    .collect(java.util.stream.Collectors.toCollection(
                            java.util.LinkedHashSet::new));
            try {
                provider.bindRuntimeCapabilities(Set.copyOf(usable));
            } catch (RuntimeException rejected) {
                log.debug("Media provider rejected runtime capability binding providerId={}",
                        provider.providerId(), rejected);
            }
        }
    }

    /** Copies one exact opaque version after checking its owner and publication state. */
    Optional<ArtifactContentReadReceipt> copyArtifactContent(
            String tenantId, String principalId, MediaArtifactVersionReference reference,
            java.io.OutputStream target, long maxBytes) throws java.io.IOException {
        ensureOpen();
        requirePrincipal(principalId);
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(target, "target");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "SOURCE_ARTIFACT",
                    "authoritative source rights resolver is unavailable");
        }
        MediaArtifact exact = artifact(tenantId, principalId, reference).orElse(null);
        if (exact == null) return Optional.empty();
        beginArtifactCopy();
        try {
            return copyVerifiedArtifactContentRegistered(tenantId, principalId, exact.artifactId(), exact.version(),
                    target, maxBytes, () -> { }, exact);
        } finally {
            endArtifactCopy();
        }
    }

    @Override
    public Optional<ArtifactContentReadReceipt> copyArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes) throws java.io.IOException {
        ensureOpen();
        requirePrincipal(principalId);
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        java.util.Objects.requireNonNull(target, "target");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "SOURCE_ARTIFACT",
                    "authoritative source rights resolver is unavailable");
        }
        if (!publishedArtifactVersion(tenantId, principalId, artifactId, expectedVersion)) return Optional.empty();
        return copyVerifiedArtifactContent(tenantId, principalId, artifactId, expectedVersion, target, maxBytes);
    }

    Optional<ArtifactContentReadReceipt> copyArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, MediaOperationDeadline deadline) throws java.io.IOException {
        ensureOpen();
        requirePrincipal(principalId);
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        java.util.Objects.requireNonNull(target, "target");
        java.util.Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "SOURCE_ARTIFACT",
                    "authoritative source rights resolver is unavailable");
        }
        if (!publishedArtifactVersion(tenantId, principalId, artifactId, expectedVersion, deadline)) {
            return Optional.empty();
        }
        return copyVerifiedArtifactContent(tenantId, principalId, artifactId, expectedVersion, target, maxBytes,
                deadline);
    }

    private boolean publishedArtifactVersion(String tenantId, String principalId, String artifactId,
                                             ArtifactVersion expectedVersion) {
        return artifactStore.artifact(tenantId, artifactId, expectedVersion)
                .filter(artifact -> principalId.equals(artifact.principalId()))
                .filter(this::recorderOutputPublished).isPresent();
    }

    private boolean publishedArtifactVersion(String tenantId, String principalId, String artifactId,
                                             ArtifactVersion expectedVersion, MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        MediaArtifact artifact = artifactStore.artifact(tenantId, artifactId, expectedVersion, deadline).orElse(null);
        deadline.requireRemainingNanos();
        if (artifact == null || !principalId.equals(artifact.principalId())) return false;
        // Recorder publication validation reads a separate job authority that has no deadline contract. Fail closed
        // before dispatching any source bytes rather than calling that unbounded authority on J19's path.
        if (isRecorderOutput(artifact)) {
            throw new UnsupportedOperationException(
                    "Deadline-bound recorder artifact publication read is not supported");
        }
        return true;
    }

    /**
     * Range read of exact immutable bytes. The whole object is verified (owner, version, size, SHA-256) in private
     * staging before any byte is exposed; only the requested slice (at most {@code maxRangeBytes}) is retained and
     * written to {@code target}. An offset at or past the end fails with MEDIA_ARTIFACT_RANGE_NOT_SATISFIABLE and
     * publishes nothing; an end beyond the object is clipped.
     */
    public Optional<MediaRuntimeContracts.ArtifactContentRangeReceipt> copyArtifactContentRange(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            long offset, long length, java.io.OutputStream target, long maxRangeBytes) throws java.io.IOException {
        ensureOpen();
        requirePrincipal(principalId);
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        java.util.Objects.requireNonNull(target, "target");
        if (offset < 0 || length < 1 || maxRangeBytes < 1) {
            throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_INVALID: offset must be >= 0 and length positive");
        }
        if (length > maxRangeBytes) {
            throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_LIMIT: range exceeds the requested byte ceiling");
        }
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "SOURCE_ARTIFACT",
                    "authoritative source rights resolver is unavailable");
        }
        if (!publishedArtifactVersion(tenantId, principalId, artifactId, expectedVersion)) return Optional.empty();
        java.io.ByteArrayOutputStream slice = new java.io.ByteArrayOutputStream((int) Math.min(length, 8192));
        long[] seen = {0};
        java.io.OutputStream window = new java.io.OutputStream() {
            @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] buffer, int from, int count) {
                long start = seen[0];
                long end = start + count;
                long lo = Math.max(start, offset);
                long hi = Math.min(end, offset + length);
                if (hi > lo) slice.write(buffer, from + (int) (lo - start), (int) (hi - lo));
                seen[0] = end;
            }
        };
        Optional<ArtifactContentReadReceipt> receipt = copyVerifiedArtifactContent(
                tenantId, principalId, artifactId, expectedVersion, window, config.maximumArtifactBytes());
        if (receipt.isEmpty()) return Optional.empty();
        long total = receipt.get().bytesCopied();
        if (offset >= total) {
            throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_NOT_SATISFIABLE: offset is at or past the end");
        }
        byte[] bytes = slice.toByteArray();
        target.write(bytes);
        return Optional.of(new MediaRuntimeContracts.ArtifactContentRangeReceipt(
                receipt.get().version(), receipt.get().sha256(), total, offset, bytes.length));
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes) throws java.io.IOException {
        return copyVerifiedArtifactContent(tenantId, principalId, artifactId, expectedVersion, target, maxBytes, () -> { });
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, Runnable beforeExposure) throws java.io.IOException {
        beginArtifactCopy();
        try {
            return copyVerifiedArtifactContentRegistered(tenantId, principalId, artifactId, expectedVersion,
                    target, maxBytes, beforeExposure);
        } finally {
            endArtifactCopy();
        }
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, MediaOperationDeadline deadline) throws java.io.IOException {
        deadline.requireRemainingNanos();
        beginArtifactCopy();
        try {
            return copyVerifiedArtifactContentRegistered(tenantId, principalId, artifactId, expectedVersion,
                    target, maxBytes, () -> deadline.requireRemainingNanos(), deadline);
        } finally {
            endArtifactCopy();
        }
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContentRegistered(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, Runnable beforeExposure) throws java.io.IOException {
        return copyVerifiedArtifactContentRegistered(tenantId, principalId, artifactId, expectedVersion,
                target, maxBytes, beforeExposure, (MediaArtifact) null);
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContentRegistered(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, Runnable beforeExposure, MediaArtifact exact) throws java.io.IOException {
        long effectiveMaxBytes = Math.min(maxBytes, config.maximumArtifactBytes());
        java.nio.file.Path staging = privateStagingFile();
        try (java.nio.channels.FileChannel stagedFile = java.nio.channels.FileChannel.open(staging,
                java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Optional<ArtifactContentReadReceipt> copied;
            try (java.io.OutputStream bounded = new BoundedArtifactReadOutputStream(
                    new NonClosingOutputStream(java.nio.channels.Channels.newOutputStream(stagedFile)), effectiveMaxBytes)) {
                copied = exact == null
                        ? artifactStore.copyContent(tenantId, principalId, artifactId, expectedVersion, bounded, effectiveMaxBytes)
                        : artifactStore.copyContent(tenantId, principalId, MediaArtifactVersionReference.from(exact),
                                bounded, effectiveMaxBytes);
            }
            if (copied.isEmpty()) return Optional.empty();
            ArtifactContentReadReceipt receipt = copied.orElseThrow();
            long stagedBytes = stagedFile.size();
            if (!receipt.version().equals(expectedVersion) || stagedBytes != receipt.bytesCopied()
                    || stagedBytes > effectiveMaxBytes || exact != null && stagedBytes != exact.sizeBytes()
                    || !receipt.sha256().equals(expectedVersion.value().substring(7))
                    || !sha256File(stagedFile).equals(receipt.sha256())) {
                throw new java.io.IOException("Media artifact content did not match its verified read receipt");
            }
            beforeExposure.run();
            stagedFile.position(0);
            transferVerified(stagedFile, target);
            return Optional.of(receipt);
        } finally {
            java.nio.file.Files.deleteIfExists(staging);
        }
    }

    private Optional<ArtifactContentReadReceipt> copyVerifiedArtifactContentRegistered(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            java.io.OutputStream target, long maxBytes, Runnable beforeExposure,
            MediaOperationDeadline deadline) throws java.io.IOException {
        deadline.requireRemainingNanos();
        long effectiveMaxBytes = Math.min(maxBytes, config.maximumArtifactBytes());
        java.nio.file.Path staging = privateStagingFile();
        try (java.nio.channels.FileChannel stagedFile = java.nio.channels.FileChannel.open(staging,
                java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            deadline.requireRemainingNanos();
            Optional<ArtifactContentReadReceipt> copied;
            try (java.io.OutputStream checked = new DeadlineCheckedOutputStream(
                    new NonClosingOutputStream(java.nio.channels.Channels.newOutputStream(stagedFile)), deadline);
                 java.io.OutputStream bounded = new BoundedArtifactReadOutputStream(checked, effectiveMaxBytes)) {
                copied = artifactStore.copyContent(tenantId, principalId, artifactId, expectedVersion,
                        bounded, effectiveMaxBytes, deadline);
            }
            deadline.requireRemainingNanos();
            if (copied.isEmpty()) return Optional.empty();
            ArtifactContentReadReceipt receipt = copied.orElseThrow();
            long stagedBytes = stagedFile.size();
            if (!receipt.version().equals(expectedVersion) || stagedBytes != receipt.bytesCopied()
                    || stagedBytes > effectiveMaxBytes
                    || !receipt.sha256().equals(expectedVersion.value().substring(7))
                    || !sha256File(stagedFile, deadline).equals(receipt.sha256())) {
                throw new java.io.IOException("Media artifact content did not match its verified read receipt");
            }
            beforeExposure.run();
            deadline.requireRemainingNanos();
            stagedFile.position(0);
            transferVerified(stagedFile, target, deadline);
            deadline.requireRemainingNanos();
            return Optional.of(receipt);
        } finally {
            java.nio.file.Files.deleteIfExists(staging);
            deadline.requireRemainingNanos();
        }
    }

    private void beginArtifactCopy() {
        synchronized (artifactReadLifecycle) {
            ensureOpen();
            activeArtifactCopies++;
            Integer depth = artifactCopyDepth.get();
            artifactCopyDepth.set(depth == null ? 1 : depth + 1);
        }
    }

    private void endArtifactCopy() {
        synchronized (artifactReadLifecycle) {
            Integer depth = artifactCopyDepth.get();
            if (depth == null || depth <= 1) artifactCopyDepth.remove();
            else artifactCopyDepth.set(depth - 1);
            activeArtifactCopies--;
            if (activeArtifactCopies == 0) artifactReadLifecycle.notifyAll();
        }
    }

    private java.nio.file.Path privateStagingFile() throws java.io.IOException {
        try {
            return java.nio.file.Files.createTempFile(artifactReadStagingPrefix, ".stage",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException unsupportedPosixPermissions) {
            return java.nio.file.Files.createTempFile(artifactReadStagingPrefix, ".stage");
        }
    }

    String artifactReadStagingPrefixForTests() {
        return artifactReadStagingPrefix;
    }

    private static String sha256File(java.nio.channels.FileChannel stagedFile) throws java.io.IOException {
        return sha256File(stagedFile, null);
    }

    private static String sha256File(java.nio.channels.FileChannel stagedFile,
                                     MediaOperationDeadline deadline) throws java.io.IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        stagedFile.position(0);
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(64 * 1024);
        while (true) {
            if (deadline != null) deadline.requireRemainingNanos();
            int count = stagedFile.read(buffer);
            if (count == -1) break;
            buffer.flip();
            digest.update(buffer);
            buffer.clear();
        }
        stagedFile.position(0);
        if (deadline != null) deadline.requireRemainingNanos();
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private static void transferVerified(java.nio.channels.FileChannel stagedFile, java.io.OutputStream target)
            throws java.io.IOException {
        transferVerified(stagedFile, target, null);
    }

    private static void transferVerified(java.nio.channels.FileChannel stagedFile, java.io.OutputStream target,
                                        MediaOperationDeadline deadline) throws java.io.IOException {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(64 * 1024);
        while (true) {
            if (deadline != null) deadline.requireRemainingNanos();
            int count = stagedFile.read(buffer);
            if (count == -1) break;
            buffer.flip();
            target.write(buffer.array(), buffer.position(), buffer.remaining());
            if (deadline != null) deadline.requireRemainingNanos();
            buffer.clear();
        }
    }

    private static final class DeadlineCheckedOutputStream extends java.io.FilterOutputStream {
        private final MediaOperationDeadline deadline;
        private DeadlineCheckedOutputStream(java.io.OutputStream target, MediaOperationDeadline deadline) {
            super(target);
            this.deadline = deadline;
        }
        @Override public void write(int value) throws java.io.IOException {
            deadline.requireRemainingNanos();
            out.write(value);
            deadline.requireRemainingNanos();
        }
        @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            deadline.requireRemainingNanos();
            out.write(bytes, offset, length);
            deadline.requireRemainingNanos();
        }
        @Override public void flush() throws java.io.IOException {
            deadline.requireRemainingNanos();
            out.flush();
            deadline.requireRemainingNanos();
        }
    }

    private static final class NonClosingOutputStream extends java.io.FilterOutputStream {
        private NonClosingOutputStream(java.io.OutputStream target) { super(target); }
        @Override public void close() throws java.io.IOException { flush(); }
    }

    private static final class BoundedArtifactReadOutputStream extends java.io.FilterOutputStream {
        private final long maxBytes;
        private long written;

        private BoundedArtifactReadOutputStream(java.io.OutputStream target, long maxBytes) {
            super(target);
            this.maxBytes = maxBytes;
        }

        @Override public void write(int value) throws java.io.IOException {
            reserve(1);
            out.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
            reserve(length);
            out.write(bytes, offset, length);
        }

        private void reserve(int length) throws java.io.IOException {
            if (length < 0 || written > maxBytes - length) {
                throw new java.io.IOException("Media artifact source exceeded the requested byte ceiling");
            }
            written += length;
        }
    }

    /** Development-only compatibility path for local providers. */
    @Override
    @Deprecated(forRemoval = false)
    public ProcessingJob submit(ProcessingJobRequest request) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        if (config.productionLike()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "authenticated Media identity is required for job submission");
        }
        if (sourceAuthorizationAuthority != null) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "source-rights resolution requires an authenticated ingress identity");
        }
        rejectGenericRenderSubmission(request);
        if (selectProcessingProviders(request).stream()
                .anyMatch(provider -> provider.processingBoundary() == ProcessingBoundary.EXTERNAL)) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, request.jobType().name(),
                    "externally effective Media jobs require an authenticated ingress identity");
        }
        return submit(request, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                request.tenantId(), request.principalId(), clock.instant()));
    }

    private static void rejectGenericRenderSubmission(ProcessingJobRequest request) {
        if (request.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.RENDER) {
            // RENDER has no source-artifact/provider request shape. Admitting it through the generic job lane
            // would bypass the accepted render snapshot and its durable LOCAL_RENDER claim/fence. Until the
            // canonical submit-render owner has resolved every required plan/profile/source/confirmation input,
            // refuse before source lookup, job creation, lease claim, or codec dispatch.
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "generic job submission cannot admit rendering; use canonical submit-render after the "
                            + "owner-resolved snapshot and durable pre-mux claim are available");
        }
    }

    /**
     * Strict source-defined transport boundary for recorder submit-render. Without a project owner, exact project
     * revision resolution cannot begin; the canonical resolved-plan, role-source, render-profile, and confirmation
     * owners are also required before a job can be admitted. This overload therefore remains fail-closed.
     */
    public Map<String, Object> submitCanonicalRenderJob(
            MediaCanonicalJobSubmitRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return submitCanonicalRenderJob(request, authenticated, null);
    }

    /** Executes the exact typed PXD-291 request only when current profile/destination and source-rights owners admit it. */
    Map<String, Object> submitCanonicalTranscodeJob(
            MediaCanonicalJobSubmitRequest.TranscodeRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return submitCanonicalTranscodeJob(request, authenticated, null, null);
    }

    Map<String, Object> submitCanonicalTranscodeJob(
            MediaCanonicalJobSubmitRequest.TranscodeRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId) {
        return submitCanonicalTranscodeJob(request, authenticated, workspaceId, null);
    }

    Map<String, Object> submitCanonicalTranscodeJob(
            MediaCanonicalJobSubmitRequest.TranscodeRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId,
            String userBearerToken) {
        return transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.TOTAL,
                () -> submitCanonicalTranscodeJobMeasured(request, authenticated, workspaceId, userBearerToken));
    }

    private Map<String, Object> submitCanonicalTranscodeJobMeasured(
            MediaCanonicalJobSubmitRequest.TranscodeRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId, String userBearerToken) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authenticated, "authenticated");
        String requestId = request.requestId();
        String requestFingerprint = "";
        try {
            if (config.productionLike()) {
                return canonicalTranscodeRejection(requestId, "NOT_ADMITTED",
                        "the PXD-291 profile remains DEV_ONLY and is not admitted in production-like runtime");
            }
            if (workloadDelegation != null && (userBearerToken == null || userBearerToken.isBlank())) {
                return canonicalTranscodeRejection(requestId, "WORKLOAD_USER_BEARER_REQUIRED",
                        "a verified user bearer is required to delegate canonical transcode work");
            }
            if (workloadDelegation != null && (workspaceId == null || workspaceId.isBlank())) {
                return canonicalTranscodeRejection(requestId, "WORKSPACE_CONTEXT_REQUIRED",
                        "a current workspace context is required to delegate canonical transcode work");
            }
            if (!jobStore.durable() || !jobStore.supportsAtomicAcceptedLifecycleEvent()) {
                return canonicalTranscodeRejection(requestId, "DURABLE_STORE_UNAVAILABLE",
                        "typed transcode requires atomic durable snapshot, reservation, and accepted-event storage");
            }
            // Resolve performs the current authoritative read. A separate readiness probe here
            // adds database round trips to every admission without establishing authorization.
            if (transcodeProfileAuthority == null) {
                return canonicalTranscodeRejection(requestId, "PROFILE_NOT_ADMITTED",
                        "current PXD-291 profile and private destination approval is unavailable");
            }
            if (sourceAuthorizationAuthority == null) {
                return canonicalTranscodeRejection(requestId, "SOURCE_RIGHTS_UNAVAILABLE",
                        "current source-use rights authority is unavailable");
            }
            var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
            candidate.requireRequest(request.inputs());
            Map<String, Object> profile = request.profile();
            String profileVersionRef = requiredText(profile.get("profileVersionRef"), "profile.profileVersionRef");
            String profileDigest = requiredText(profile.get("configurationDigest"), "profile.configurationDigest");
            String providerProfileRef = requiredText(profile.get("profileRef"), "profile.profileRef");
            String providerProfileVersion = requiredText(profile.get("profileVersion"), "profile.profileVersion");
            var profileDecision = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.PROFILE,
                    () -> transcodeProfileAuthority.resolve(request.inputs(), authenticated));
            if (profileDecision == null || !profileDecision.binds(request.inputs(), clock.instant())
                    || !profileVersionRef.equals(profileDecision.profileVersionRef())
                    || !providerProfileRef.equals(profileDecision.providerProfileRef())
                    || !providerProfileVersion.equals(profileDecision.providerProfileVersion())
                    || !profileDigest.equals(profileDecision.configurationDigest())
                    || !candidate.destinationClassification().equals(profileDecision.destinationClassification())) {
                return canonicalTranscodeRejection(requestId, "PROFILE_NOT_ADMITTED",
                        "the current profile authority did not admit the exact profile configuration and private destination");
            }

            MediaArtifact source = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.SOURCE,
                    () -> artifactStore.artifact(authenticated.tenantId(), request.inputs().source())
                    .filter(value -> value.principalId().equals(authenticated.principalId()))
                    .filter(value -> value.artifactId().equals(request.inputs().source().artifactId()))
                    .filter(value -> value.versionId().equals(request.inputs().source().versionId()))
                    .filter(value -> value.contentType().equals(candidate.sourceContentType()))
                    .filter(value -> value.expiresAt().isAfter(clock.instant()))
                    .filter(this::recorderOutputPublished)
                    .orElse(null));
            if (source == null) {
                return canonicalTranscodeRejection(requestId, "SOURCE_NOT_FOUND_OR_STALE",
                        "the exact authenticated WAV source version is unavailable");
            }
            MediaProcessingProvider provider = processingProviders.stream()
                    .filter(value -> value instanceof MediaDevFfmpegTranscodeProvider local
                            && local.matchesDeployment(profileDecision.configurationDigest(), profileDecision.targetSchemaDigest()))
                    .filter(value -> value.capabilities().contains(JobType.TRANSCODE))
                    .filter(value -> usableProcessingProvider(value, false))
                    .findFirst().orElse(null);
            if (provider == null) {
                return canonicalTranscodeRejection(requestId, "PROVIDER_UNAVAILABLE",
                        "the configured DEV FFmpeg/ffprobe transcode provider is unavailable");
            }
            Map<String, Object> budget = request.resourceBudget();
            long maximumInputBytes = ((Number) budget.get("maximumInputBytes")).longValue();
            long maximumOutputBytes = ((Number) budget.get("maximumOutputBytes")).longValue();
            int maximumAttempts = ((Number) budget.get("maximumAttempts")).intValue();
            long maximumCostUnits = ((Number) budget.get("maximumCostUnits")).longValue();
            if (maximumInputBytes > 256L * 1024 * 1024 || source.sizeBytes() > maximumInputBytes
                    || maximumOutputBytes > config.maximumArtifactBytes()
                    || maximumAttempts != 1 || request.maximumDurationMs() > config.jobTimeout().toMillis()
                    || !profileDecision.admitsBudget(maximumInputBytes, maximumOutputBytes, maximumAttempts,
                            maximumCostUnits, request.maximumDurationMs())) {
                return canonicalTranscodeRejection(requestId, "RESOURCE_BUDGET_NOT_ADMITTED",
                        "the requested budget exceeds the bounded single-attempt DEV transcode profile");
            }
            DataClassification sourceClassification;
            try {
                sourceClassification = DataClassification.valueOf(
                        source.classification().trim().toUpperCase(java.util.Locale.ROOT));
            } catch (RuntimeException malformed) {
                return canonicalTranscodeRejection(requestId, "SOURCE_NOT_ADMITTED",
                        "the exact source classification is unavailable");
            }
            Map<String, Object> providerParameters = Map.of(
                    "container", candidate.container(),
                    "sampleRateHz", candidate.sampleRateHz(),
                    "channels", candidate.channels());
            var governance = new MediaGovernanceContext("", request.purpose(), sourceClassification, "local",
                    Set.of("local"), false, "source-bound", false, false, "",
                    com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                    com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
            ProcessingJobRequest processingRequest = new ProcessingJobRequest(
                    requestId, authenticated.tenantId(), authenticated.principalId(), requestId,
                    source.artifactId(), source.version().value(), JobType.TRANSCODE, provider.providerId(),
                    providerParameters, governance, MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                    MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
            provider.validateSubmission(processingRequest);
            MediaSourceAuthorizationContracts.Request rightsRequest = sourceAuthorizationRequest(
                    processingRequest, source, provider);
            MediaSourceAuthorizationContracts.Decision rightsDecision = transcodeAdmissionMetrics.measure(
                    MediaTranscodeAdmissionMetrics.Stage.RIGHTS,
                    () -> sourceAuthorizationAuthority.resolve(rightsRequest, authenticated));
            if (rightsDecision != null && rightsDecision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                return canonicalTranscodeRejection(requestId, "SOURCE_RIGHTS_UNAVAILABLE",
                        "current source-use rights authority is unavailable");
            }
            if (rightsDecision == null || rightsDecision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || rightsDecision.evidence() == null || !rightsDecision.evidence().matches(rightsRequest)
                    || !rightsDecision.evidence().currentAt(clock)) {
                return canonicalTranscodeRejection(requestId, "SOURCE_RIGHTS_NOT_ADMITTED",
                        "current source-use rights do not admit this exact local transcode");
            }
            MediaSourceAuthorizationContracts.Evidence evidence = rightsDecision.evidence();
            ConsentDecision consent = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.CONSENT,
                    () -> consentForSourceAuthorization(processingRequest, provider, evidence));
            if (evidence.humanConsentDisposition()
                    == MediaSourceAuthorizationContracts.HumanConsentDisposition.UNRESOLVED
                    || (evidence.humanConsentDisposition()
                            == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                    && !consent.verified())) {
                return canonicalTranscodeRejection(requestId, "CONSENT_NOT_ADMITTED",
                        "current consent is unavailable for the exact WAV source version");
            }
            requestFingerprint = MediaJobRequestFingerprint.computeTranscode(processingRequest,
                    List.of(new ProviderDescriptor(provider.providerId(), provider.providerVersion(),
                            provider.modelVersion(JobType.TRANSCODE))), request.inputs(), request.purposeRef(),
                    request.fallbackPolicy(), request.resourceBudget(), request.maximumDurationMs(), providerProfileRef,
                    providerProfileVersion, profileVersionRef, profileDigest, profileDecision.targetSchemaDigest());
            MediaTranscodeSubmissionSnapshot snapshot = new MediaTranscodeSubmissionSnapshot(
                    MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION, authenticated.tenantId(),
                    authenticated.principalId(), UUID.randomUUID().toString(), requestId,
                    MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                    profileDecision.targetSchemaDigest(), MediaTranscodeSubmissionSnapshot.CAPABILITY_REF,
                    providerProfileRef, providerProfileVersion, profileVersionRef,
                    request.purpose(), request.purposeRef(), requestFingerprint, request.inputs());
            List<String> acceptanceRefs = List.of(profileDecision.decisionRef(), evidence.rightsDecisionId(),
                    evidence.policyDecisionId());
            ReservationFacts reservation = new ReservationFacts(profileDigest,
                    maximumInputBytes, maximumOutputBytes, maximumAttempts,
                    maximumCostUnits, acceptanceRefs, request.maximumDurationMs());

            Optional<ProcessingJob> prior = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.DURABLE_READ,
                    () -> jobStore.findByRequest(authenticated.tenantId(), requestId));
            ProcessingJob accepted;
            if (prior.isPresent()) {
                accepted = prior.orElseThrow();
                if (!accepted.requestFingerprint().equals(requestFingerprint)
                        || accepted.jobType() != JobType.TRANSCODE
                        || !accepted.principalId().equals(authenticated.principalId())) {
                    return canonicalTranscodeRejection(requestId, "IDEMPOTENCY_CONFLICT",
                            "requestId is already bound to a different canonical transcode request");
                }
                MediaTranscodeSubmissionSnapshot requestedSnapshot = snapshot;
                snapshot = jobStore.findTranscodeSubmissionSnapshot(accepted.tenantId(), accepted.jobId())
                        .filter(requestedSnapshot::sameSubmission).orElse(null);
                if (snapshot == null) return canonicalTranscodeUnknown(requestId,
                        "the original durable transcode snapshot could not be verified");
                reservation = jobStore.findTranscodeReservationFacts(accepted.tenantId(), accepted.jobId())
                        .filter(value -> value.profileConfigurationDigest().equals(profileDigest)).orElse(null);
                if (reservation == null) return canonicalTranscodeUnknown(requestId,
                        "the original durable transcode reservation could not be verified");
            } else {
                String jobId = snapshot.jobId();
                accepted = new ProcessingJob(jobId, requestId, authenticated.tenantId(), authenticated.principalId(),
                        source.artifactId(), JobType.TRANSCODE, provider.providerId(), JobStatus.ACCEPTED,
                        clock.instant(), null, null, Map.of(), "", 1, source.version().value(), requestFingerprint,
                        MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                        MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
                MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                        "media:media.job.accepted:" + jobId + ":1", "media.job.accepted", accepted.tenantId(),
                        accepted.principalId(), requestId, requestId, "processing-job", jobId, 1,
                        source.classification(), accepted.createdAt(), Map.of("jobId", jobId,
                                "operationRef", "media.operation-slice.submit-job",
                                "admissionState", "ACCEPTED"));
                String submissionDigest = sha256Hex(MediaJobRequestFingerprint.canonicalJson(
                        Map.of("requestFingerprint", requestFingerprint, "snapshot", snapshot.originalSubmissionFingerprint(),
                                "source", request.inputs().source().canonicalRef())));
                ProcessingJob proposed = accepted;
                MediaTranscodeSubmissionSnapshot proposedSnapshot = snapshot;
                ReservationFacts proposedReservation = reservation;
                accepted = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.DURABLE_WRITE,
                        () -> jobStore.createTranscodeJob(proposed, submissionDigest, proposedSnapshot,
                                proposedReservation, acceptedEvent, workspaceId));
                if (!accepted.jobId().equals(jobId)) {
                    snapshot = jobStore.findTranscodeSubmissionSnapshot(accepted.tenantId(), accepted.jobId())
                            .orElseThrow(() -> new IllegalStateException("winning transcode snapshot is unavailable"));
                }
            }
            // A successful createTranscodeJob atomically persists the supplied workspace and
            // checks it on a concurrent replay. Only the earlier read path needs a separate check.
            if (prior.isPresent() && !canonicalTranscodeReplayWorkspaceMatches(
                    jobStore.lifecycleWorkspaceId(accepted.tenantId(), accepted.jobId()), workspaceId)) {
                return canonicalTranscodeRejection(requestId, "IDEMPOTENCY_CONFLICT",
                        "requestId is already bound to a different lifecycle workspace");
            }
            if (accepted.status() == JobStatus.ACCEPTED && workloadDelegation != null) {
                try {
                    ProcessingJob delegated = accepted;
                    transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.DELEGATION, () -> {
                        // Creation atomically binds the workspace; the earlier replay path checked it.
                        // The returned delegation binding must still match before the live Shared resolve.
                        var binding = ensureWorkloadDelegation(delegated, workspaceId, userBearerToken,
                                () -> workspaceId);
                        requireCurrentWorkloadDelegation(delegated, 1, binding);
                        return null;
                    });
                } catch (WorkloadDelegationDeniedException denied) {
                    if (!markWorkloadDelegationNoEffect(accepted, "WORKLOAD_DELEGATION_DENIED")) {
                        return canonicalTranscodeUnknown(requestId, "delegation refusal could not be durably reconciled");
                    }
                    return canonicalTranscodeRejection(requestId, "WORKLOAD_DELEGATION_DENIED",
                            "current workspace membership denied this canonical transcode attempt");
                } catch (WorkloadDelegationConflictException conflict) {
                    if (!markWorkloadDelegationNoEffect(accepted, "WORKLOAD_DELEGATION_CONFLICT")) {
                        return canonicalTranscodeUnknown(requestId, "delegation conflict could not be durably reconciled");
                    }
                    return canonicalTranscodeRejection(requestId, "WORKLOAD_DELEGATION_CONFLICT",
                            "canonical transcode delegation binding conflicts with the accepted attempt");
                } catch (RuntimeException unavailable) {
                    return canonicalTranscodeUnknown(requestId,
                            "current Shared workload authority could not be verified before dispatch");
                }
            }
            if (accepted.status() == JobStatus.ACCEPTED && activeJobs.get(accepted.jobId()) == null) {
                String acceptedJobId = accepted.jobId();
                List<MediaProcessingProvider> selected = List.of(provider);
                Cancellation cancellation = new Cancellation();
                ProcessingJob dispatchJob = accepted;
                Duration activationBudget = request.maximumDurationMs() > config.jobTimeout().toMillis()
                        ? config.jobTimeout() : Duration.ofMillis(request.maximumDurationMs());
                var execution = new CanonicalTranscodeExecution(snapshot, reservation,
                        profileDecision, evidence, activationBudget);
                var submission = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.DISPATCH,
                        () -> transcodeActivationScheduler.submit(acceptedJobId, future -> {
                            JobControl control = new JobControl(cancellation, future);
                            if (activeJobs.putIfAbsent(acceptedJobId, control) != null) return false;
                            future.whenComplete((ignored, failure) -> activeJobs.remove(acceptedJobId, control));
                            return true;
                        }, cancellation, () -> {
                            if (!closed.get()) finalizeScheduledTranscodeCancellation(dispatchJob);
                        }, () -> activateScheduledTranscode(dispatchJob, processingRequest, selected,
                                cancellation, evidence, authenticated, execution, source)));
                if (submission == MediaTranscodeActivationScheduler.Submission.REJECTED) {
                    // The durable ACCEPTED row remains available for authenticated same-ID replay.
                    return canonicalTranscodeUnknown(requestId, "durable transcode activation is awaiting retry");
                }
            }
            return Map.of("outcome", "REQUEST_ACKNOWLEDGED",
                    "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                    "operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                    "requestId", requestId, "observedAt", clock.instant().toString(),
                    "durableAdmissionReceipt", Map.of("jobId", accepted.jobId(),
                            "requestFingerprint", requestFingerprint,
                            "snapshotSchemaVersion", snapshot.schemaVersion(),
                            "attemptNumber", 1));
        } catch (MediaCapabilityNotAdmittedException denied) {
            return canonicalTranscodeRejection(requestId, "NOT_ADMITTED", denied.getMessage());
        } catch (RuntimeException unavailable) {
            StackTraceElement[] trace = unavailable.getStackTrace();
            String failureSite = trace.length == 0 ? "unknown" : trace[0].getClassName() + "." + trace[0].getMethodName();
            audit.warn("MEDIA_CANONICAL_TRANSCODE_SUBMIT_UNKNOWN requestId={} failureType={} failureSite={}",
                    requestId, unavailable.getClass().getSimpleName(), failureSite);
            return canonicalTranscodeUnknown(requestId,
                    "canonical transcode admission could not be durably verified");
        }
    }

    static boolean canonicalTranscodeReplayWorkspaceMatches(
            Optional<String> persistedWorkspaceId, String currentWorkspaceId) {
        return persistedWorkspaceId != null
                && Objects.equals(persistedWorkspaceId.orElse(null), currentWorkspaceId);
    }

    private static Map<String, Object> canonicalTranscodeRejection(String requestId, String code, String message) {
        return Map.of("outcome", "REJECTED", "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                "operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION, "requestId", requestId,
                "error", Map.of("code", code, "message", message));
    }

    private static Map<String, Object> canonicalTranscodeUnknown(String requestId, String message) {
        return Map.of("outcome", "UNKNOWN_OUTCOME", "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                "operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION, "requestId", requestId,
                "error", Map.of("code", "UNKNOWN_OUTCOME", "message", message));
    }

    /** Reconciles only the exact already-produced typed transcode output; this path never dispatches provider work. */
    Map<String, Object> reconcileCanonicalTranscodeJob(
            MediaCanonicalJobReconcileRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authenticated, "authenticated");
        if (config.productionLike()) throw new SecurityException("production reconciliation is not admitted");
        if (!jobStore.durable()) throw new IllegalStateException("durable reconciliation is unavailable");
        MediaSharedJobReconciliationPolicy reconciliationPolicy =
                new MediaSharedJobReconciliationPolicy(sharedPolicyRuntime, clock);
        MediaSharedJobReconciliationPolicy.Authorization initialOperationAuthority =
                reconciliationPolicy.requireCurrent(authenticated, request.jobId(), request.requestId(), null);
        ProcessingJob job = jobStore.find(authenticated.tenantId(), request.jobId()).orElse(null);
        if (job == null || !job.principalId().equals(authenticated.principalId())) {
            throw new SecurityException("job is not available in the authenticated caller scope");
        }
        if (job.jobType() != JobType.TRANSCODE
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())) {
            throw new IllegalStateException("job type or operation does not permit reconciliation");
        }

        java.nio.file.Path outputFile = null;
        com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt existingReceipt = null;
        try {
            MediaTranscodeSubmissionSnapshot snapshot = jobStore.findTranscodeSubmissionSnapshot(
                            job.tenantId(), job.jobId()).orElse(null);
            ProcessingAttempt attempt = jobStore.findProcessingAttempt(job.tenantId(), job.jobId(), 1).orElse(null);
            List<String> missingAttemptBindings = new ArrayList<>();
            if (snapshot == null) missingAttemptBindings.add("snapshot-missing");
            else {
                if (!snapshot.tenantId().equals(job.tenantId())) missingAttemptBindings.add("snapshot-tenant");
                if (!snapshot.principalId().equals(job.principalId())) missingAttemptBindings.add("snapshot-principal");
                if (!snapshot.jobId().equals(job.jobId())) missingAttemptBindings.add("snapshot-job");
                if (!snapshot.originalSubmitRequestId().equals(job.requestId())) missingAttemptBindings.add("snapshot-request");
                if (!snapshot.originalSubmissionFingerprint().equals(job.requestFingerprint())) {
                    missingAttemptBindings.add("snapshot-fingerprint");
                }
            }
            if (attempt == null) missingAttemptBindings.add("attempt-missing");
            else {
                if (!attempt.tenantId().equals(job.tenantId())) missingAttemptBindings.add("attempt-tenant");
                if (!attempt.jobId().equals(job.jobId())) missingAttemptBindings.add("attempt-job");
                if (!attempt.requestId().equals(job.requestId())) missingAttemptBindings.add("attempt-request");
                if (!attempt.providerId().equals(job.providerId())) missingAttemptBindings.add("attempt-provider");
                if (snapshot != null && !("sha256:" + attempt.requestFingerprint())
                        .equals(snapshot.originalSubmissionFingerprint())) {
                    missingAttemptBindings.add("attempt-fingerprint");
                }
                if (attempt.executionKind() != AttemptExecutionKind.PROVIDER) missingAttemptBindings.add("attempt-kind");
                if (attempt.finality() != AttemptFinality.UNKNOWN && attempt.finality() != AttemptFinality.SUCCEEDED) {
                    missingAttemptBindings.add("attempt-finality");
                }
                if (attempt.providerOperationId().isBlank()) missingAttemptBindings.add("provider-operation-id");
                if (attempt.providerReceiptId().isBlank()) missingAttemptBindings.add("provider-receipt-id");
            }
            if (!missingAttemptBindings.isEmpty()) {
                audit.warn("MEDIA_TRANSCODE_RECONCILIATION_ATTEMPT_BINDING_UNAVAILABLE jobId={} checks={}",
                        job.jobId(), String.join(",", missingAttemptBindings));
                throw new IllegalStateException("exact accepted provider attempt is unavailable");
            }
            var command = new com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand(
                    authenticated.tenantId(), authenticated.principalId(), request.jobId(), request.requestId(),
                    request.expectedJobVersion());
            Optional<com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt> prior =
                    jobStore.findCurrentTranscodeReconciliation(command, snapshot, attempt);
            if (prior.isPresent() && "SUCCEEDED".equals(prior.orElseThrow().outcome())) {
                reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                        request.requestId(), initialOperationAuthority.policyVersion());
                return transcodeReconciliationResponse(prior.orElseThrow(), request.jobId());
            }
            existingReceipt = prior.orElse(null);
            boolean originalVersion = job.status() == JobStatus.OUTCOME_UNKNOWN
                    && job.version() == request.expectedJobVersion();
            boolean activeReconciliationReplay = existingReceipt != null
                    && job.status() == JobStatus.OUTCOME_UNKNOWN
                    && job.version() == existingReceipt.jobVersion()
                    && existingReceipt.jobVersion() == request.expectedJobVersion() + 1;
            if (!originalVersion && !activeReconciliationReplay) {
                throw new IllegalStateException("job status or expected version does not permit reconciliation");
            }
            if (transcodeProfileAuthority == null || sourceAuthorizationAuthority == null
                    || !transcodeProfileAuthority.ready() || !sourceAuthorizationAuthority.ready()
                    || !artifactStore.durable() || !jobStore.durable()) {
                if (existingReceipt != null) {
                    reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                            request.requestId(), initialOperationAuthority.policyVersion());
                    return transcodeReconciliationResponse(existingReceipt, request.jobId());
                }
                throw new IllegalStateException("reconciliation authority is unavailable");
            }

            var reservation = jobStore.findTranscodeReservationFacts(job.tenantId(), job.jobId()).orElse(null);
            var profile = transcodeProfileAuthority.resolve(snapshot.inputs(), authenticated);
            if (reservation == null || !currentTranscodeProfileMatches(profile, snapshot, reservation)) {
                throw new SecurityException("profile or destination authority is not current");
            }
            var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
            MediaArtifact source = artifactStore.artifact(job.tenantId(), snapshot.inputs().source())
                    .filter(value -> value.principalId().equals(job.principalId()))
                    .filter(value -> value.contentType().equals(candidate.sourceContentType()))
                    .filter(value -> value.expiresAt().isAfter(clock.instant()))
                    .orElse(null);
            if (source == null) throw new SecurityException("exact source version is not current");
            MediaProcessingProvider provider = processingProviders.stream()
                    .filter(value -> value.providerId().equals(attempt.providerId()))
                    .filter(value -> value instanceof MediaDevFfmpegTranscodeProvider local
                            && local.matchesDeployment(profile.configurationDigest(), profile.targetSchemaDigest()))
                    .filter(value -> value.capabilities().contains(JobType.TRANSCODE))
                    .filter(MediaProcessingProvider::reconcilesExpiredAttempts)
                    .findFirst().orElse(null);
            if (provider == null) throw new IllegalStateException("provider finality observer is unavailable");
            var requestParameters = Map.<String, Object>of(
                    "container", candidate.container(), "sampleRateHz", candidate.sampleRateHz(),
                    "channels", candidate.channels());
            DataClassification classification = DataClassification.valueOf(
                    source.classification().trim().toUpperCase(java.util.Locale.ROOT));
            var governance = new MediaGovernanceContext("", snapshot.acceptedPurpose(), classification,
                    "local", Set.of("local"), false, "source-bound", false, false, "",
                    com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                    com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
            ProcessingJobRequest processingRequest = new ProcessingJobRequest(
                    job.requestId(), job.tenantId(), job.principalId(), job.requestId(), source.artifactId(),
                    source.version().value(), JobType.TRANSCODE, provider.providerId(), requestParameters,
                    governance, snapshot.targetOperationRef(), snapshot.targetOperationVersion());
            MediaSourceAuthorizationContracts.Request rightsRequest = sourceAuthorizationRequest(
                    processingRequest, source, provider);
            var rightsDecision = MediaRightsConsentComposition.withJobParameters(processingRequest.parameters(),
                    () -> sourceAuthorizationAuthority.resolve(rightsRequest, authenticated));
            if (rightsDecision == null || rightsDecision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || rightsDecision.evidence() == null || !rightsDecision.evidence().matches(rightsRequest)
                    || !rightsDecision.evidence().currentAt(clock)) {
                throw new SecurityException("source rights are not current");
            }
            var rightsEvidence = rightsDecision.evidence();
            ConsentDecision consent = consentForSourceAuthorization(processingRequest, provider, rightsEvidence);
            if (rightsEvidence.humanConsentDisposition()
                    == MediaSourceAuthorizationContracts.HumanConsentDisposition.UNRESOLVED
                    || (rightsEvidence.humanConsentDisposition()
                            == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                    && !consent.verified())) {
                throw new SecurityException("source consent is not current");
            }

            ProviderAttemptObservation observation = awaitProviderFinalityObservation(
                    provider.reconcileAttempt(attempt.query()));
            if (observation == null || !observation.query().equals(attempt.query())
                    || !observation.providerReceiptId().equals(attempt.providerReceiptId())
                    || observation.finality() != AttemptFinality.SUCCEEDED
                    || !source.sha256().equals(observation.result().get("sourceSha256"))
                    || !transcodeOutputManifestMatches(observation.result(), candidate)) {
                throw new IllegalStateException("provider finality is not verified");
            }
            long maximumOutputBytes = Math.min(config.maximumArtifactBytes(), reservation.maximumOutputBytes());
            java.security.MessageDigest outputDigest = MessageDigest.getInstance("SHA-256");
            outputFile = privateProviderOutputStagingFile();
            ProviderOutputDescriptor descriptor;
            BoundedDigestOutputStream bounded;
            try (java.io.OutputStream file = java.nio.file.Files.newOutputStream(outputFile,
                    java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                bounded = new BoundedDigestOutputStream(file, maximumOutputBytes, outputDigest);
                descriptor = provider.copyCommittedOutput(attempt.query(), bounded, maximumOutputBytes)
                        .orElseThrow(() -> new IllegalStateException("exact committed provider output is unavailable"));
                bounded.flush();
            }
            String digest = HexFormat.of().formatHex(outputDigest.digest());
            if (descriptor.kind() != ProviderOutputKind.DELIVERY_PACKAGE
                    || descriptor.byteCount() != java.nio.file.Files.size(outputFile)
                    || descriptor.byteCount() != bounded.bytesWritten() || !descriptor.sha256().equals(digest)
                    || !descriptor.contentType().equals(candidate.outputContentType())
                    || !Objects.equals(observation.result().get("outputSha256"), digest)
                    || !exactPackageByteCount(observation.result().get("outputBytes"), descriptor.byteCount())
                    || !Objects.equals(observation.result().get("outputContentType"), descriptor.contentType())
                    || !descriptor.expiresAt().isAfter(clock.instant())) {
                throw new IllegalStateException("provider output does not match the exact accepted attempt");
            }

            String attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    job.tenantId(), job.jobId(), attempt.attemptNumber());
            Instant attemptCreatedAt = jobStore.latestAttempt(job.tenantId(), job.jobId())
                    .filter(value -> value.attemptNumber() == attempt.attemptNumber())
                    .map(com.ghatana.media.runtime.MediaRuntimeContracts.JobAttempt::createdAt)
                    .orElseThrow(() -> new IllegalStateException("exact persisted attempt creation time is unavailable"));
            Instant packageExpiry = min(source.expiresAt(), descriptor.expiresAt(), attemptCreatedAt.plus(Duration.ofDays(7)));
            Instant packageNow = clock.instant();
            if (!packageExpiry.isAfter(packageNow)) {
                throw new IllegalStateException("recovered output is expired");
            }
            Duration retention = Duration.ofMillis(Duration.between(packageNow, packageExpiry).toMillis());
            if (retention.isZero() || retention.isNegative()) {
                throw new IllegalStateException("recovered output has less than one millisecond of retention");
            }
            String extension = descriptor.contentType().equals("audio/flac") ? "flac" : "bin";
            Map<String, Object> packageMetadata = Map.ofEntries(
                    Map.entry("derivation", "TRANSCODE"), Map.entry("attemptId", attemptId),
                    Map.entry("sourceSha256", source.sha256()), Map.entry("jobId", job.jobId()),
                    Map.entry("requestId", job.requestId()), Map.entry("providerId", provider.providerId()),
                    Map.entry("providerVersion", provider.providerVersion()),
                    Map.entry("providerOperationId", attempt.providerOperationId()),
                    Map.entry("providerReceiptId", attempt.providerReceiptId()),
                    Map.entry("contentType", descriptor.contentType()),
                    Map.entry("byteCount", descriptor.byteCount()), Map.entry("sha256", descriptor.sha256()));
            UploadRequest uploadRequest = new UploadRequest(job.tenantId(), job.principalId(),
                    "transcode-recovered-" + safeArtifactName(job.jobId()) + "-attempt-" + attempt.attemptNumber()
                            + "." + extension,
                    descriptor.contentType(), descriptor.byteCount(), descriptor.sha256(), source.classification(),
                    retention, packageMetadata, packageExpiry);
            String workspaceId = jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElse(null);
            UploadSession upload = artifactStore.beginReconciledDeliveryPackage(uploadRequest, attemptId, workspaceId);
            if (upload.status() == UploadStatus.OPEN) {
                int chunkLimit = Math.max(1, config.maximumChunkBytes());
                try (java.io.InputStream input = java.nio.file.Files.newInputStream(outputFile)) {
                    byte[] buffer = new byte[chunkLimit];
                    int index = 0;
                    for (int read; (read = input.read(buffer)) != -1; index++) {
                        if (read > 0) artifactStore.append(job.tenantId(), job.principalId(), upload.uploadId(), index,
                                java.util.Arrays.copyOf(buffer, read), maximumOutputBytes);
                    }
                }
            }
            var staged = artifactStore.stageReconciledDeliveryPackage(
                    job.tenantId(), job.principalId(), upload.uploadId());
            reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                    request.requestId(), initialOperationAuthority.policyVersion());
            var finalReceipt = jobStore.finalizeReconciledTranscode(command, snapshot, attempt,
                    observation, artifactStore, staged, request.requestId(),
                    (context, sha256, bytes) -> {
                        reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                                request.requestId(), initialOperationAuthority.policyVersion());
                        var currentProfile = transcodeProfileAuthority.revalidate(profile,
                                snapshot.inputs(), authenticated);
                        if (!currentTranscodeProfileMatches(currentProfile, snapshot, reservation)) {
                            throw new SecurityException("current profile or destination approval changed");
                        }
                        MediaArtifact currentSource = artifactStore.artifact(job.tenantId(), snapshot.inputs().source())
                                .filter(value -> value.principalId().equals(job.principalId()))
                                .filter(value -> value.sha256().equals(source.sha256()))
                                .filter(value -> value.expiresAt().isAfter(clock.instant()))
                                .orElseThrow(() -> new SecurityException("exact source version is no longer current"));
                        MediaSourceAuthorizationContracts.Request currentRequest = sourceAuthorizationRequest(
                                processingRequest, currentSource, provider);
                        var currentRights = MediaRightsConsentComposition.withJobParameters(
                                processingRequest.parameters(), () -> sourceAuthorizationAuthority.revalidate(
                                        currentRequest, rightsEvidence, authenticated));
                        if (currentRights == null || currentRights.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                                || currentRights.evidence() == null || !currentRights.evidence().matches(currentRequest)
                                || !currentRights.evidence().currentAt(clock)
                                || !currentRights.evidence().rightsDecisionId().equals(rightsEvidence.rightsDecisionId())
                                || !sha256.equals(staged.sha256()) || bytes != staged.sizeBytes()) {
                            throw new SecurityException("current source rights or staged output changed");
                        }
                        requireCurrentSourceAuthorization(processingRequest, currentSource, provider,
                                currentRights.evidence(), authenticated);
                        ProviderAttemptObservation finalObservation;
                        try {
                            finalObservation = provider.reconcileAttempt(attempt.query())
                                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("provider finality readback was interrupted", interrupted);
                        } catch (java.util.concurrent.ExecutionException failed) {
                            throw new IllegalStateException("provider finality readback failed", failed.getCause());
                        } catch (java.util.concurrent.TimeoutException timedOut) {
                            throw new IllegalStateException("provider finality readback timed out", timedOut);
                        }
                        if (finalObservation == null || !finalObservation.query().equals(attempt.query())
                                || finalObservation.finality() != AttemptFinality.SUCCEEDED
                                || !finalObservation.providerReceiptId().equals(attempt.providerReceiptId())
                                || !finalObservation.result().equals(observation.result())
                                || !transcodeOutputManifestMatches(finalObservation.result(), candidate)
                                || !Objects.equals(finalObservation.result().get("outputSha256"), staged.sha256())
                                || !exactPackageByteCount(finalObservation.result().get("outputBytes"), staged.sizeBytes())) {
                            throw new SecurityException("provider finality changed before T05");
                        }
                        return currentRights.evidence().rightsDecisionId();
                    });
            return transcodeReconciliationResponse(finalReceipt, request.jobId());
        } catch (MediaSharedJobReconciliationPolicy.DeniedException
                | MediaSharedJobReconciliationPolicy.UnavailableException currentPolicyFailure) {
            throw currentPolicyFailure;
        } catch (SecurityException denied) {
            if (existingReceipt != null) {
                reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                        request.requestId(), initialOperationAuthority.policyVersion());
                return transcodeReconciliationResponse(existingReceipt, request.jobId());
            }
            throw denied;
        } catch (Exception unavailable) {
            if (existingReceipt != null) {
                reconciliationPolicy.requireCurrent(authenticated, job.jobId(),
                        request.requestId(), initialOperationAuthority.policyVersion());
                return transcodeReconciliationResponse(existingReceipt, request.jobId());
            }
            StackTraceElement[] trace = unavailable.getStackTrace();
            String failureSite = trace.length == 0 ? "unknown"
                    : trace[0].getClassName() + "." + trace[0].getMethodName() + ":" + trace[0].getLineNumber();
            audit.warn("MEDIA_TRANSCODE_RECONCILIATION_UNKNOWN jobId={} failureType={} failureSite={}",
                    request.jobId(), unavailable.getClass().getSimpleName(), failureSite);
            throw new IllegalStateException("recovered output could not be safely finalized", unavailable);
        } finally {
            if (outputFile != null) {
                try { java.nio.file.Files.deleteIfExists(outputFile); }
                catch (java.io.IOException cleanupFailure) {
                    audit.warn("MEDIA_TRANSCODE_RECONCILIATION_OUTPUT_CLEANUP_FAILED jobId={}", request.jobId());
                }
            }
        }
    }

    private boolean currentTranscodeProfileMatches(
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority.Decision decision,
            MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation) {
        return decision != null && decision.binds(snapshot.inputs(), clock.instant())
                && decision.profileVersionRef().equals(snapshot.profileVersionRef())
                && decision.providerProfileRef().equals(snapshot.profileRef())
                && decision.providerProfileVersion().equals(snapshot.profileVersion())
                && decision.targetSchemaDigest().equals(snapshot.targetSchemaDigest())
                && decision.configurationDigest().equals(reservation.profileConfigurationDigest())
                && reservation.profileDecisionRef().equals(decision.decisionRef())
                && decision.admitsBudget(reservation.maximumInputBytes(), reservation.maximumOutputBytes(),
                        reservation.maximumAttempts(), reservation.maximumCostUnits(), reservation.maximumDurationMs());
    }

    static ProviderAttemptObservation awaitProviderFinalityObservation(
            CompletableFuture<ProviderAttemptObservation> observation)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return observation.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    private Map<String, Object> transcodeReconciliationResponse(
            com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt receipt,
            String jobId) {
        if (!Set.of("SUCCEEDED", "UNKNOWN_OUTCOME").contains(receipt.outcome())
                || !receipt.requestFingerprint().matches("(?:sha256:)?[0-9a-f]{64}")
                || receipt.receiptRef().isBlank() || receipt.acceptedSnapshotRef().isBlank()
                || !receipt.originalSubmissionFingerprint().matches("(?:sha256:)?[0-9a-f]{64}")
                || receipt.resolvedAttemptId().isBlank() || receipt.jobVersion() < 1) {
            throw new IllegalStateException("Durable reconciliation receipt is incomplete");
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("outcome", receipt.outcome());
        response.put("operationRef", receipt.operationRef());
        response.put("jobId", jobId);
        response.put("requestId", receipt.requestId());
        response.put("reconciliationRequestFingerprint", receipt.requestFingerprint().startsWith("sha256:")
                ? receipt.requestFingerprint() : "sha256:" + receipt.requestFingerprint());
        response.put("reconciliationReceiptRef", receipt.receiptRef());
        response.put("acceptedRequestSnapshotRef", receipt.acceptedSnapshotRef());
        response.put("originalSubmissionFingerprint", receipt.originalSubmissionFingerprint().startsWith("sha256:")
                ? receipt.originalSubmissionFingerprint() : "sha256:" + receipt.originalSubmissionFingerprint());
        response.put("resolvedAttemptId", receipt.resolvedAttemptId());
        response.put("jobVersion", receipt.jobVersion());
        if ("SUCCEEDED".equals(receipt.outcome())) {
            String manifestDigest = receipt.outputManifestDigest();
            boolean completeTerminalEvidence = canonicalArtifactVersionReference(receipt.outputVersionRef())
                    && !receipt.packageRegistrationReceiptRef().isBlank()
                    && manifestDigest.matches("sha256:[0-9a-f]{64}")
                    && receipt.outputManifestRef().equals("media-transcode-output-manifest:v1:"
                            + manifestDigest.substring("sha256:".length()))
                    && !receipt.t05TransitionRef().isBlank()
                    && !receipt.terminalJobRevisionRef().isBlank()
                    && !receipt.terminalReadbackRef().isBlank();
            if (!completeTerminalEvidence) {
                throw new IllegalStateException("Durable reconciliation receipt is incomplete");
            }
            response.put("outputs", List.of(Map.of("artifactVersionRef", receipt.outputVersionRef())));
        } else {
            response.put("outputs", List.of());
        }
        response.put("observedAt", clock.instant().toString());
        return Map.copyOf(response);
    }

    private static boolean canonicalArtifactVersionReference(String value) {
        try {
            return MediaArtifactVersionReference.parse(value).canonicalRef().equals(value);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean exactPackageByteCount(Object observed, long expected) {
        if (!(observed instanceof Number number)) return false;
        try {
            return new java.math.BigDecimal(number.toString()).longValueExact() == expected;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return false;
        }
    }

    /** The restart receipt must still describe the exact target profile before it can become a terminal success. */
    static boolean transcodeOutputManifestMatches(
            Map<String, Object> result, MediaDevTranscodeProfileCatalog.Candidate candidate) {
        return result != null && candidate != null
                && Objects.equals(result.get("container"), candidate.container())
                && exactPackageByteCount(result.get("sampleRateHz"), candidate.sampleRateHz())
                && exactPackageByteCount(result.get("channels"), candidate.channels())
                && Objects.equals(result.get("codec"), candidate.codec())
                && Objects.equals(result.get("outputContentType"), candidate.outputContentType());
    }

    record CanonicalTranscodeExecution(
            MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority.Decision profileDecision,
            MediaSourceAuthorizationContracts.Evidence sourceRights, Duration maximumDuration,
            ProcessingContext.MonotonicDeadline deadline) {
        CanonicalTranscodeExecution(MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
                com.ghatana.media.runtime.MediaTranscodeProfileAuthority.Decision profileDecision,
                MediaSourceAuthorizationContracts.Evidence sourceRights, Duration maximumDuration) {
            this(snapshot, reservation, profileDecision, sourceRights, maximumDuration,
                    ProcessingContext.MonotonicDeadline.after(maximumDuration));
        }
    }

    /**
     * Source-resolves the exact project revision and its one non-empty timeline-derived source subset before
     * refusing incomplete recorder plans. This project subset is not the complete plan manifest: role-bound
     * capture/narration/caption/credit sources, immutable profile, and host-observed confirmation still require
     * their own authorities, so this method creates no job.
     */
    public Map<String, Object> submitCanonicalRenderJob(
            MediaCanonicalJobSubmitRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        Map<String, Object> canonicalRequest = request.canonicalRequest();
        Map<String, Object> directRequestFields = request.directRequestFields();
        Object rawTargets = directRequestFields.get("exactTargetRefs");
        if (!(rawTargets instanceof List<?> targets) || targets.size() != 1
                || !(targets.getFirst() instanceof Map<?, ?> target)
                || !(target.get("identity") instanceof Map<?, ?> targetIdentity)
                || !(targetIdentity.get("tenantId") instanceof String targetTenantId)
                || !authenticated.tenantId().equals(targetTenantId)) {
            throw new SecurityException("Canonical render request does not match the authenticated tenant");
        }
        Object rawProfile = canonicalRequest.get("profile");
        if (!(rawProfile instanceof Map<?, ?> profile)
                || !java.util.Objects.equals(profile.get("profileRef"), directRequestFields.get("renderProfileRef"))) {
            throw new IllegalArgumentException("Canonical render profile references do not match");
        }
        String requestFingerprint = canonicalRenderSubmissionFingerprint(
                canonicalRequest, directRequestFields, authenticated);
        MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedProjectRevision = request.projectRevisionRef();
        if (requestedProjectRevision != null) {
            try {
                var projectSourceSubset = MediaCanonicalRenderProjectSourceResolver.resolve(
                        requestedProjectRevision, authenticated, projectTimelineOwner);
                if (projectSourceSubset.orderedArtifactVersionRefs().stream()
                        .anyMatch(reference -> !authenticated.tenantId().equals(reference.tenantId()))) {
                    return canonicalRenderRejection(request, requestFingerprint,
                            "SOURCE_NOT_FOUND_OR_NOT_VISIBLE",
                            "a project timeline source is outside the authenticated tenant scope");
                }
            } catch (MediaCanonicalRenderProjectSourceResolver.ResolutionFailure unavailable) {
                String message = unavailable.getMessage();
                if ("SOURCE_UNAVAILABLE".equals(unavailable.errorCode())) {
                    message = "the exact project revision resolved but its timeline-derived source subset is "
                            + "unavailable: " + unavailable.getMessage()
                            + "; role-bound capture/narration/caption/credit sources, an immutable "
                            + "render-profile version, and host-observed confirmation are also required";
                }
                return canonicalRenderRejection(request, requestFingerprint, unavailable.errorCode(), message);
            }
        } else {
            return canonicalRenderRejection(request, requestFingerprint, "SOURCE_UNAVAILABLE",
                    "project-free plan resolution is outside the admitted PXD-288 binding");
        }
        // Exact project revision resolution alone cannot establish the plan-selected source manifest, narration/
        // caption/credit roles, capture receipts, a profile version, or confirmation.
        return canonicalRenderRejection(request, requestFingerprint, "SOURCE_UNAVAILABLE",
                "the exact project revision resolved and its ordered timeline-derived source subset was derived, "
                        + "but scene-run and role-bound capture/narration/caption/credit "
                        + "sources, an immutable render-profile version, and host-observed confirmation are not "
                        + "available from their owners; no job was created");
    }

    /**
     * Admits the source-defined DEV_ONLY render only after the existing project owner, render profile, source
     * versions, current rights, host confirmation, capacity permit and durable snapshot are all resolved.
     */
    public Map<String, Object> submitCanonicalRenderJob(
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            MediaDevCompositeRenderRuntime compositeRenderOwner) {
        return submitCanonicalRenderJob(
                request, authenticated, projectTimelineOwner, compositeRenderOwner, null);
    }

    public Map<String, Object> submitCanonicalRenderJob(
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            MediaDevCompositeRenderRuntime compositeRenderOwner,
            String workspaceId) {
        return submitCanonicalRenderJob(request, authenticated, projectTimelineOwner,
                compositeRenderOwner, workspaceId, null);
    }

    public Map<String, Object> submitCanonicalRenderJob(
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            MediaDevCompositeRenderRuntime compositeRenderOwner,
            String workspaceId,
            String userBearerToken) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authenticated, "authenticated");
        String transportFingerprint;
        try {
            transportFingerprint = canonicalRenderSubmissionFingerprint(
                    request.canonicalRequest(), request.directRequestFields(), authenticated);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(
                    "canonical submit-render request could not be fingerprinted before admission", invalid);
        }
        if (!jobStore.durable()) {
            return canonicalRenderRejection(request, transportFingerprint, "DURABLE_STORE_UNAVAILABLE",
                    "submit-render requires the existing durable Media job store");
        }
        if (workloadDelegation != null && (userBearerToken == null || userBearerToken.isBlank())) {
            return canonicalRenderRejection(request, transportFingerprint, "WORKLOAD_USER_BEARER_REQUIRED",
                    "a verified user bearer is required to delegate canonical render work");
        }
        String rawFingerprint = transportFingerprint.substring("sha256:".length());
        final Optional<ProcessingJob> prior;
        try {
            prior = jobStore.findCanonicalRenderByRequest(
                    authenticated.tenantId(), authenticated.principalId(), request.requestId());
        } catch (RuntimeException unavailable) {
            return canonicalRenderUnknown(request, transportFingerprint,
                    "durable job request identity could not be read");
        }
        if (prior.isPresent()) {
            ProcessingJob existing = prior.orElseThrow();
            if (!renderRequestIdentityMatches(existing, rawFingerprint, authenticated)) {
                return canonicalRenderRejection(request, transportFingerprint,
                        "IDEMPOTENCY_CONFLICT", "requestId is already bound to a different canonical submit-render request");
            }
            RenderSubmissionSnapshot storedSnapshot;
            try {
                storedSnapshot = jobStore.findRenderSubmissionSnapshot(existing.tenantId(), existing.jobId())
                        .orElseThrow(() -> new IllegalStateException("persisted render snapshot is unavailable"));
            } catch (RuntimeException unavailable) {
                return canonicalRenderUnknown(request, transportFingerprint,
                        "the original durable admission receipt snapshot could not be read");
            }
            Map<String, Object> replayFailure = resumeExactCanonicalRenderReplay(
                    existing, storedSnapshot, request, rawFingerprint, transportFingerprint,
                    authenticated, projectTimelineOwner, compositeRenderOwner, userBearerToken);
            if (replayFailure != null) return replayFailure;
            return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint, storedSnapshot, existing,
                    "SAME_REQUEST_REPLAY");
        }
        if (compositeRenderOwner == null || projectTimelineOwner == null) {
            return canonicalRenderRejection(request, transportFingerprint, "SOURCE_UNAVAILABLE",
                    "the existing project timeline and local composite render owners are required");
        }
        if (config.productionLike()) {
            return canonicalRenderRejection(request, transportFingerprint, "NOT_ADMITTED",
                    "the selected recorder profile is DEV_ONLY and is not admitted in production-like runtime");
        }
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
            return canonicalRenderRejection(request, transportFingerprint, "SOURCE_RIGHTS_UNAVAILABLE",
                    "the existing current source-rights authority is required for every render source");
        }

        final MediaCanonicalRecorderRenderPlanResolver.Resolved resolved;
        try {
            resolved = compositeRenderOwner.resolveCanonicalRecorderPlan(
                    request, authenticated, projectTimelineOwner, clock.instant());
        } catch (MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure unavailable) {
            return canonicalRenderRejection(request, transportFingerprint,
                    unavailable.errorCode(), unavailable.getMessage());
        } catch (SecurityException denied) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "CONFIRMATION_REQUIRED", "host confirmation does not match the resolved render effect");
        } catch (RuntimeException invalid) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "INVALID_REQUEST", "submit-render did not match the owner-resolved plan and profile");
        }
        if (workspaceId != null && !workspaceId.equals(resolved.workspaceId())) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "WORKSPACE_CONTEXT_MISMATCH",
                    "retained workspace preference does not match the exact source project workspace");
        }
        if (!authenticated.tenantId().equals(resolved.plan().projectRevision().tenantId())) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "SOURCE_NOT_FOUND_OR_NOT_VISIBLE", "the resolved project revision is outside the authenticated tenant");
        }

        final Map<String, Object> requestedExecutionBounds;
        try {
            requestedExecutionBounds = canonicalRenderExecutionBounds(request, resolved, compositeRenderOwner);
        } catch (CanonicalRenderBoundsException unsupported) {
            return canonicalRenderRejection(request, transportFingerprint, "UNSUPPORTED", unsupported.getMessage());
        } catch (RuntimeException invalid) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "INVALID_REQUEST", "submit-render resource bounds are invalid");
        }

        final List<MediaArtifact> sourceArtifacts;
        final List<SourceRightsDecisionRef> rightsReferences;
        final Map<String, Object> executionBounds;
        final MediaDevCompositeRenderRuntime.RecorderToolchainBinding toolchain;
        try {
            sourceArtifacts = resolveExactRenderSourceArtifacts(resolved, authenticated);
            MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                    resolved.profile().version().profileRef(), resolved.plan().orderedRoleSources(), sourceArtifacts);
            compositeRenderOwner.requireRecorderCaptionBindings(authenticated, resolved, sourceArtifacts);
            executionBounds = bindCanonicalRenderHostBounds(
                    resolved, sourceArtifacts, requestedExecutionBounds, compositeRenderOwner);
            toolchain = compositeRenderOwner.measureRecorderToolchain(resolved.rendererRequest());
            rightsReferences = resolveInitialRenderRights(
                    resolved, sourceArtifacts, authenticated, toolchain.providerVersion());
        } catch (CanonicalRenderBoundsException unsupported) {
            return canonicalRenderRejection(request, transportFingerprint, "UNSUPPORTED", unsupported.getMessage());
        } catch (SourceRightsCheckUnavailableException unavailable) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "SOURCE_UNAVAILABLE", "an exact source artifact or current rights decision is unavailable");
        } catch (MediaCapabilityNotAdmittedException denied) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "SOURCE_RIGHTS_NOT_ADMITTED", "current exact source rights do not admit local rendering");
        } catch (RuntimeException unavailable) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "SOURCE_UNAVAILABLE", "an exact source artifact or current rights decision is unavailable");
        }

        // Bind each planned role to supported exact artifact metadata before accepting the job.
        // Decoder validation remains part of the render attempt after its source-use checks.
        var roleSources = resolved.plan().orderedRoleSources();
        for (int index = 0; index < roleSources.size(); index++) {
            var role = roleSources.get(index).role();
            if (!MediaDevCompositeRenderRuntime.supportsSourceType(
                    role.trackKind(), sourceArtifacts.get(index).contentType())) {
                return canonicalRenderRejection(request, transportFingerprint, "UNSUPPORTED",
                        "an exact source artifact format is not supported for recorder role " + role);
            }
        }

        Map<String, Object> purposeAndRights = new LinkedHashMap<>(resolved.resolvedPurposeFields());
        if (MediaJ18RenderContracts.isMultitrackProfile(resolved.profile().version().profileRef())) {
            var exactOwnerRequest = resolved.rendererRequest();
            purposeAndRights.put("projectRevisionRef", Map.of(
                    "tenantId", authenticated.tenantId(),
                    "projectId", exactOwnerRequest.projectId(),
                    "revisionId", exactOwnerRequest.revisionId()));
            purposeAndRights.put("timelineRef", Map.of(
                    "tenantId", authenticated.tenantId(),
                    "projectId", exactOwnerRequest.projectId(),
                    "timelineId", exactOwnerRequest.timelineId(),
                    "semanticVersionId", exactOwnerRequest.timelineSemanticVersionId()));
        }
        purposeAndRights.put("renderExecutionBounds", executionBounds);
        Map<String, Object> processingBinding = new LinkedHashMap<>(Map.of(
                "providerId", MediaDevCompositeRenderRuntime.ENGINE,
                "providerVersion", toolchain.providerVersion(),
                "processingBoundary", ProcessingBoundary.LOCAL.name(),
                "processingRegion", "local",
                "providerRetention", ProviderDataRetention.NONE.name()));
        if (!toolchain.identity().isEmpty()) processingBinding.put("toolchainIdentity", toolchain.identity());
        purposeAndRights.put("renderProcessingBinding", processingBinding);
        purposeAndRights.put("sourceRightsDecisionRefs", rightsReferences.stream()
                .map(MediaRuntime::sourceRightsDecisionValue).toList());
        RenderSubmissionSnapshot snapshot;
        try {
            snapshot = new RenderSubmissionSnapshot(
                    RenderSubmissionSnapshot.VERSION,
                    request.requestId(),
                    rawFingerprint,
                    RenderSubmissionSnapshot.OPERATION_REF,
                    1,
                    resolved.planVersion(),
                    resolved.sourceSnapshot(),
                    resolved.confirmationReceipt(),
                    resolved.profile().version(),
                    resolved.typedInputs(),
                    List.of(),
                    purposeAndRights,
                    MediaCanonicalRecorderRenderPlanResolver.OUTPUT_SLOT,
                    resolved.requiredCompanionArtifacts());
        } catch (RuntimeException invalidSnapshot) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "SNAPSHOT_INVALID", "the owner-resolved render snapshot is internally inconsistent");
        }

        final MediaDevRenderAdmission.Permit permit;
        try {
            permit = devAdmission.acquire(MediaDevRenderAdmission.LANE_RENDER, "mp4", authenticated.tenantId());
        } catch (MediaDevRenderAdmission.CapacityExhaustedException exhausted) {
            return canonicalRenderRejection(request, transportFingerprint,
                    MediaDevRenderAdmission.CAPACITY_CODE, "local render capacity is exhausted");
        }
        Instant acceptedAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        ProcessingJob candidate = new ProcessingJob(
                UUID.randomUUID().toString(), request.requestId(), authenticated.tenantId(),
                authenticated.principalId(), "", JobType.RENDER, "", JobStatus.ACCEPTED,
                acceptedAt, null, null, Map.of(), "", 1, "", rawFingerprint,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
        final ProcessingJob accepted;
        try {
            if (jobStore.supportsAtomicAcceptedLifecycleEvent()) {
                String eventClassification = sourceArtifacts.stream()
                        .map(MediaArtifact::classification)
                        .map(MediaRuntime::acceptedEventClassification)
                        .max(Comparator.comparingInt(value -> DataClassification.valueOf(value).ordinal()))
                        .orElse(DataClassification.RESTRICTED.name());
                MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                        "media:media.job.accepted:" + candidate.jobId() + ":" + candidate.version(),
                        "media.job.accepted", candidate.tenantId(), candidate.principalId(),
                        request.requestId(), candidate.requestId(), "processing-job", candidate.jobId(),
                        candidate.version(), eventClassification, candidate.createdAt(), Map.of(
                                "jobId", candidate.jobId(),
                                "operationRef", "media.operation-slice.submit-job",
                                "admissionState", "ACCEPTED"));
                accepted = jobStore.createRenderJob(
                        candidate, rawFingerprint, snapshot, acceptedEvent, resolved.workspaceId());
            } else {
                accepted = jobStore.createRenderJob(candidate, rawFingerprint, snapshot, resolved.workspaceId());
            }
        } catch (RuntimeException unavailable) {
            permit.close();
            final Optional<ProcessingJob> raced;
            try {
                raced = jobStore.findCanonicalRenderByRequest(
                        authenticated.tenantId(), authenticated.principalId(), request.requestId());
            } catch (RuntimeException readUnavailable) {
                return canonicalRenderUnknown(request, transportFingerprint,
                        "durable render admission could not be confirmed");
            }
            if (raced.isPresent()) {
                ProcessingJob existing = raced.orElseThrow();
                if (!renderRequestIdentityMatches(existing, rawFingerprint, authenticated)) {
                    return canonicalRenderRejection(request, transportFingerprint,
                            "IDEMPOTENCY_CONFLICT", "requestId is already bound to a different canonical submit-render request");
                }
                RenderSubmissionSnapshot stored;
                try {
                    stored = jobStore.findRenderSubmissionSnapshot(existing.tenantId(), existing.jobId())
                            .orElse(null);
                } catch (RuntimeException unavailableSnapshot) {
                    return canonicalRenderUnknown(request, transportFingerprint,
                            "the raced render receipt snapshot could not be read");
                }
                if (stored == null) {
                    return canonicalRenderUnknown(request, transportFingerprint,
                            "the original durable admission receipt snapshot could not be read");
                }
                Map<String, Object> replayFailure = resumeExactCanonicalRenderReplay(
                        existing, stored, request, rawFingerprint, transportFingerprint,
                        authenticated, projectTimelineOwner, compositeRenderOwner, userBearerToken);
                if (replayFailure != null) return replayFailure;
                return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint, stored, existing,
                        "SAME_REQUEST_REPLAY");
            }
            return canonicalRenderUnknown(request, transportFingerprint,
                    "durable render admission could not be confirmed");
        }
        if (!candidate.jobId().equals(accepted.jobId())) {
            permit.close();
            if (!renderRequestIdentityMatches(accepted, rawFingerprint, authenticated)) {
                return canonicalRenderRejection(request, transportFingerprint,
                        "IDEMPOTENCY_CONFLICT", "requestId is already bound to a different canonical submit-render request");
            }
            RenderSubmissionSnapshot stored;
            try {
                stored = jobStore.findRenderSubmissionSnapshot(accepted.tenantId(), accepted.jobId())
                        .orElse(null);
            } catch (RuntimeException unavailableSnapshot) {
                return canonicalRenderUnknown(request, transportFingerprint,
                        "the raced render receipt snapshot could not be read");
            }
            if (stored == null) {
                return canonicalRenderUnknown(request, transportFingerprint,
                        "the original durable admission receipt snapshot could not be read");
            }
            Map<String, Object> replayFailure = resumeExactCanonicalRenderReplay(
                    accepted, stored, request, rawFingerprint, transportFingerprint,
                    authenticated, projectTimelineOwner, compositeRenderOwner, userBearerToken);
            if (replayFailure != null) return replayFailure;
            return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint, stored, accepted,
                    "SAME_REQUEST_REPLAY");
        }

        Map<String, Object> delegationFailure = prepareCanonicalWorkloadDelegation(
                accepted, resolved.workspaceId(), userBearerToken, request, transportFingerprint);
        if (delegationFailure != null) {
            permit.close();
            return delegationFailure;
        }
        if (activeRecorderRenderJobs.add(accepted.jobId())) {
            scheduleCanonicalRender(accepted, snapshot, resolved.rendererRequest(), authenticated,
                    compositeRenderOwner, sourceArtifacts, rightsReferences, permit);
        } else {
            permit.close();
        }
        return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint, resolved, accepted);
    }

    private static boolean renderRequestIdentityMatches(
            ProcessingJob existing,
            String rawFingerprint,
            AuthenticatedPrincipal authenticated) {
        return existing.jobType() == JobType.RENDER
                && existing.tenantId().equals(authenticated.tenantId())
                && existing.principalId().equals(authenticated.principalId())
                && existing.requestFingerprint().equals(rawFingerprint)
                && RenderSubmissionSnapshot.OPERATION_REF.equals(existing.canonicalTargetOperationRef())
                && Long.valueOf(1L).equals(existing.canonicalTargetOperationVersion());
    }

    /** Revalidate the exact accepted owner bindings before replaying its receipt or resuming unfinished work. */
    private Map<String, Object> resumeExactCanonicalRenderReplay(
            ProcessingJob existing,
            RenderSubmissionSnapshot storedSnapshot,
            MediaCanonicalJobSubmitRequest request,
            String rawFingerprint,
            String transportFingerprint,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            MediaDevCompositeRenderRuntime compositeRenderOwner,
            String userBearerToken) {
        if (projectTimelineOwner == null || compositeRenderOwner == null) {
            return canonicalRenderUnknown(request, transportFingerprint,
                    "the original render receipt cannot be replayed without its current plan and render owners");
        }
        if (config.productionLike()) {
            return canonicalRenderRejection(request, transportFingerprint, "NOT_ADMITTED",
                    "the DEV_ONLY recorder profile is not admitted by the current runtime");
        }
        if (sourceAuthorizationAuthority == null) {
            return canonicalRenderUnknown(request, transportFingerprint,
                    "the current source-rights authority is unavailable for exact replay");
        }
        try {
            // Check the exact durable source-rights decisions before resolving FILE performance owners.
            // A revoked source is a definitive refusal even when the FILE owner can no longer approve it.
            // Unavailable authority remains an unknown outcome through the existing exception mapping.
            String providerVersion = renderReplayProviderVersion(existing.status(), storedSnapshot, () -> {
                if (compositeRenderOwner.protectedRecorderToolchainConfigured()) {
                    throw new IllegalArgumentException("legacy snapshot has no accepted recorder toolchain evidence");
                }
                return compositeRenderOwner.rendererProviderVersion();
            });
            List<MediaArtifact> sourceArtifacts = resolveExactRenderSourceArtifacts(storedSnapshot, authenticated);
            requireCurrentRenderReplayRights(storedSnapshot, sourceArtifacts, authenticated, providerVersion);
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved =
                    compositeRenderOwner.resolveCanonicalRecorderPlan(
                            request, authenticated, projectTimelineOwner, clock.instant());
            if (!storedSnapshot.sourceSnapshot().equals(resolved.sourceSnapshot())) {
                throw new IllegalStateException("render replay source snapshot changed");
            }
            Map<String, Object> requestedBounds = canonicalRenderExecutionBounds(
                    request, resolved, compositeRenderOwner);
            MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                    resolved.profile().version().profileRef(), resolved.plan().orderedRoleSources(), sourceArtifacts);
            compositeRenderOwner.requireRecorderCaptionBindings(authenticated, resolved, sourceArtifacts);
            Map<String, Object> currentExecutionBounds = bindCanonicalRenderHostBounds(
                    resolved, sourceArtifacts, requestedBounds, compositeRenderOwner);
            requireRenderReplayMatches(existing, storedSnapshot, resolved, rawFingerprint,
                    authenticated, currentExecutionBounds);
            Map<String, Object> workloadFailure = prepareCanonicalWorkloadDelegation(
                    existing, resolved.workspaceId(), userBearerToken, request, transportFingerprint);
            if (workloadFailure != null) return workloadFailure;
            if (existing.status() == JobStatus.ACCEPTED) {
                scheduleAcceptedCanonicalRender(existing, resolved.rendererRequest(), authenticated,
                        compositeRenderOwner);
            } else if (existing.status() == JobStatus.OUTCOME_UNKNOWN) {
                scheduleUnknownCanonicalRenderReconciliation(existing, resolved, authenticated,
                        compositeRenderOwner);
            }
            return null;
        } catch (MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure unavailable) {
            if ("SOURCE_UNAVAILABLE".equals(unavailable.errorCode())) {
                return canonicalRenderUnknown(request, transportFingerprint,
                        "the exact project-backed render owner is temporarily unavailable");
            }
            return canonicalRenderRejection(request, transportFingerprint,
                    unavailable.errorCode(), unavailable.getMessage());
        } catch (CanonicalRenderBoundsException unsupported) {
            return canonicalRenderRejection(request, transportFingerprint, "UNSUPPORTED", unsupported.getMessage());
        } catch (SecurityException denied) {
            return canonicalRenderRejection(request, transportFingerprint,
                    "CONFIRMATION_REQUIRED", "host confirmation does not match the resolved render effect");
        } catch (CanonicalRenderReplayRightsDeniedException denied) {
            return canonicalRenderRejection(request, transportFingerprint, "SOURCE_RIGHTS_NOT_ADMITTED",
                    "current exact source rights do not admit replay of the accepted render request");
        } catch (CanonicalRenderReplayRightsUnavailableException unavailable) {
            return canonicalRenderUnknown(request, transportFingerprint,
                    "current exact source-rights evidence could not be revalidated for replay");
        } catch (RuntimeException unavailableOrChanged) {
            audit.warn("MEDIA_CANONICAL_RENDER_REPLAY_NOT_RESUMED tenantId={} jobId={} failureType={}",
                    existing.tenantId(), existing.jobId(), unavailableOrChanged.getClass().getSimpleName());
            return canonicalRenderUnknown(request, transportFingerprint,
                    "the exact owner-bound render snapshot or current authority could not be revalidated");
        }
    }

    private void scheduleAcceptedCanonicalRender(
            ProcessingJob accepted,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            AuthenticatedPrincipal authenticated,
            MediaDevCompositeRenderRuntime compositeRenderOwner) {
        if (accepted.status() != JobStatus.ACCEPTED || !activeRecorderRenderJobs.add(accepted.jobId())) return;
        try {
            if (jobStore.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1).isPresent()) {
                activeRecorderRenderJobs.remove(accepted.jobId());
                return;
            }
            RenderSubmissionSnapshot snapshot = jobStore.findRenderSubmissionSnapshot(
                    accepted.tenantId(), accepted.jobId()).orElseThrow();
            MediaDevRenderAdmission.Permit permit = devAdmission.acquire(
                    MediaDevRenderAdmission.LANE_RENDER, "mp4", accepted.tenantId());
            scheduleCanonicalRender(accepted, snapshot, rendererRequest, authenticated,
                    compositeRenderOwner, List.of(), decodeSourceRightsDecisionRefs(snapshot), permit);
        } catch (MediaDevRenderAdmission.CapacityExhaustedException exhausted) {
            activeRecorderRenderJobs.remove(accepted.jobId());
        } catch (RuntimeException unavailable) {
            activeRecorderRenderJobs.remove(accepted.jobId());
            audit.warn("MEDIA_CANONICAL_RENDER_REPLAY_NOT_SCHEDULED tenantId={} jobId={} failureType={}",
                    accepted.tenantId(), accepted.jobId(), unavailable.getClass().getSimpleName());
        }
    }

    /** Schedules read-only reconciliation of the original LOCAL_RENDER effect; it never rerenders an UNKNOWN job. */
    private void scheduleUnknownCanonicalRenderReconciliation(
            ProcessingJob unknown,
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            AuthenticatedPrincipal authenticated,
            MediaDevCompositeRenderRuntime compositeRenderOwner) {
        if (unknown.status() != JobStatus.OUTCOME_UNKNOWN || !activeRecorderRenderJobs.add(unknown.jobId())) return;
        if (workloadDelegation != null) {
            try {
                ProcessingAttempt attempt = jobStore.findProcessingAttempt(
                        unknown.tenantId(), unknown.jobId(), 1).orElse(null);
                if (attempt == null || !workloadDelegationCurrent(unknown, attempt)) {
                    activeRecorderRenderJobs.remove(unknown.jobId());
                    return;
                }
            } catch (RuntimeException unavailable) {
                activeRecorderRenderJobs.remove(unknown.jobId());
                return;
            }
        }
        final MediaDevRenderAdmission.Permit permit;
        try {
            // Reconciliation performs bounded exact-byte reads and a full decode, so it shares the render bulkhead.
            permit = devAdmission.acquire(MediaDevRenderAdmission.LANE_RENDER, "mp4", unknown.tenantId());
        } catch (MediaDevRenderAdmission.CapacityExhaustedException exhausted) {
            activeRecorderRenderJobs.remove(unknown.jobId());
            audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_CAPACITY_EXHAUSTED tenantId={} jobId={}",
                    unknown.tenantId(), unknown.jobId());
            return;
        }
        CompletableFuture<ProcessingJob> completion = executeRecorderRender(permit, () -> {
            try {
                return reconcileUnknownCanonicalRender(unknown, resolved, authenticated, compositeRenderOwner);
            } finally {
                activeRecorderRenderJobs.remove(unknown.jobId());
            }
        });
        completion.whenComplete((result, failure) -> {
            activeRecorderRenderJobs.remove(unknown.jobId());
            if (failure != null) {
                audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_FAILED tenantId={} jobId={} failureType={}",
                        unknown.tenantId(), unknown.jobId(), failure.getClass().getSimpleName());
            } else if (result != null && result.status() != JobStatus.COMPLETED) {
                audit.warn("MEDIA_CANONICAL_RENDER_REMAINS_UNKNOWN tenantId={} jobId={}",
                        unknown.tenantId(), unknown.jobId());
            }
        });
    }

    private void scheduleCanonicalRender(
            ProcessingJob accepted,
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            AuthenticatedPrincipal authenticated,
            MediaDevCompositeRenderRuntime compositeRenderOwner,
            List<MediaArtifact> initialSourceArtifacts,
            List<SourceRightsDecisionRef> acceptedRights,
            MediaDevRenderAdmission.Permit permit) {
        CanonicalRenderCancellation cancellation = new CanonicalRenderCancellation(accepted);
        if (activeCanonicalRenderCancellations.putIfAbsent(accepted.jobId(), cancellation) != null) {
            permit.close();
            throw new IllegalStateException("canonical render cancellation slot is already active");
        }
        CompletableFuture<ProcessingJob> completion;
        try {
            completion = executeRecorderRender(permit, () -> {
                try {
                    return executeCanonicalRender(accepted, snapshot, rendererRequest, authenticated,
                            compositeRenderOwner, initialSourceArtifacts, acceptedRights, cancellation);
                } finally {
                    activeRecorderRenderJobs.remove(accepted.jobId());
                    activeCanonicalRenderCancellations.remove(accepted.jobId(), cancellation);
                }
            });
        } catch (RuntimeException | Error failure) {
            activeCanonicalRenderCancellations.remove(accepted.jobId(), cancellation);
            throw failure;
        }
        completion.whenComplete((ignored, failure) -> {
            activeRecorderRenderJobs.remove(accepted.jobId());
            activeCanonicalRenderCancellations.remove(accepted.jobId(), cancellation);
            if (failure != null) {
                audit.warn("MEDIA_CANONICAL_RENDER_WORKER_FAILED tenantId={} jobId={} failureType={}",
                        accepted.tenantId(), accepted.jobId(), failure.getClass().getSimpleName());
            }
        });
    }

    private void requireRenderReplayMatches(
            ProcessingJob existing,
            RenderSubmissionSnapshot stored,
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            String rawFingerprint,
            AuthenticatedPrincipal authenticated,
            Map<String, Object> executionBounds) {
        if (existing.jobType() != JobType.RENDER
                || !existing.tenantId().equals(authenticated.tenantId())
                || !existing.principalId().equals(authenticated.principalId())
                || !existing.requestFingerprint().equals(rawFingerprint)
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(existing.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(existing.canonicalTargetOperationVersion())) {
            throw new IllegalStateException("render replay identity changed");
        }
        if (!stored.requestId().equals(existing.requestId())
                || !stored.requestFingerprint().equals(rawFingerprint)
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(stored.targetOperationRef())
                || stored.targetOperationVersion() != 1L
                || !stored.resolvedPlan().equals(resolved.planVersion())
                || !stored.sourceSnapshot().equals(resolved.sourceSnapshot())
                || !stored.renderProfile().equals(resolved.profile().version())
                || !stored.typedInputs().equals(resolved.typedInputs())
                || !stored.requiredCompanionArtifacts().equals(resolved.requiredCompanionArtifacts())
                || !Objects.equals(stored.resolvedPurposeAndRightsDecisionRefs().get("purpose"),
                        resolved.resolvedPurposeFields().get("purpose"))
                || !Objects.equals(stored.resolvedPurposeAndRightsDecisionRefs().get("purposeRef"),
                        resolved.resolvedPurposeFields().get("purposeRef"))
                || !renderExecutionBoundsCurrentMatches(
                        stored.resolvedPurposeAndRightsDecisionRefs().get("renderExecutionBounds"), executionBounds)
                || !confirmationReceiptMatches(stored.explicitConfirmation(), resolved.confirmationReceipt())) {
            throw new IllegalStateException("render replay snapshot changed");
        }
    }

    private static boolean renderExecutionBoundsCurrentMatches(Object persisted, Map<String, Object> current) {
        if (!(persisted instanceof Map<?, ?> persistedBounds)) return false;
        Set<String> fields = Set.of("maximumDurationMs", "maximumInputBytes", "maximumOutputBytes",
                "maximumAttempts", "maximumCostUnits", "effectiveMaximumInputBytes",
                "effectiveMaximumOutputBytes", "effectiveMaximumDurationFrames",
                "effectiveMaximumSourceBytes", "effectiveMaximumClips");
        if (!persistedBounds.keySet().equals(fields) || !current.keySet().equals(fields)) return false;
        for (String field : fields) {
            try {
                if (exactLong(persistedBounds.get(field), field) != exactLong(current.get(field), field)) return false;
            } catch (RuntimeException malformed) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> canonicalRenderExecutionBounds(
            MediaCanonicalJobSubmitRequest request,
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            MediaDevCompositeRenderRuntime owner) {
        Map<String, Object> canonical = request.canonicalRequest();
        Map<?, ?> deadline = requireObject(canonical.get("deadline"), "deadline");
        Map<?, ?> budget = requireObject(canonical.get("resourceBudget"), "resourceBudget");
        long maximumDurationMs = positiveLong(deadline.get("maximumDurationMs"), "deadline.maximumDurationMs");
        long maximumInputBytes = positiveLong(budget.get("maximumInputBytes"), "resourceBudget.maximumInputBytes");
        long maximumOutputBytes = positiveLong(budget.get("maximumOutputBytes"), "resourceBudget.maximumOutputBytes");
        long maximumAttempts = positiveLong(budget.get("maximumAttempts"), "resourceBudget.maximumAttempts");
        long maximumCostUnits = nonNegativeLong(budget.get("maximumCostUnits"), "resourceBudget.maximumCostUnits");
        Map<?, ?> profileBudget = requireObject(
                resolved.profile().configuration().get("resourceBudget"), "profile.resourceBudget");
        long profileOutputBytes = positiveLong(profileBudget.get("maxOutputBytes"), "profile.maxOutputBytes");
        long effectiveOutputBytes = Math.min(Math.min(maximumOutputBytes, profileOutputBytes),
                owner.config().maxOutputBytes());
        if (effectiveOutputBytes < 1) {
            throw new CanonicalRenderBoundsException("the selected profile and host have no usable output budget");
        }
        return Map.ofEntries(
                Map.entry("maximumDurationMs", maximumDurationMs),
                Map.entry("maximumInputBytes", maximumInputBytes),
                Map.entry("maximumOutputBytes", maximumOutputBytes),
                Map.entry("maximumAttempts", maximumAttempts),
                Map.entry("maximumCostUnits", maximumCostUnits),
                Map.entry("effectiveMaximumOutputBytes", effectiveOutputBytes));
    }

    private static Map<String, Object> bindCanonicalRenderHostBounds(
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            List<MediaArtifact> sourceArtifacts,
            Map<String, Object> requestedBounds,
            MediaDevCompositeRenderRuntime owner) {
        MediaDevCompositeRenderRuntime.Config host = owner.config();
        Map<?, ?> profileBudget = requireObject(
                resolved.profile().configuration().get("resourceBudget"), "profile.resourceBudget");
        long profileDurationSeconds = positiveLong(
                profileBudget.get("maxDurationSeconds"), "profile.maxDurationSeconds");
        long profileTotalInputBytes = positiveLong(
                profileBudget.get("maxTotalSourceBytes"), "profile.maxTotalSourceBytes");
        long profileMaxClips = positiveLong(profileBudget.get("maxClips"), "profile.maxClips");
        long profileMaxOutputBytes = positiveLong(profileBudget.get("maxOutputBytes"), "profile.maxOutputBytes");
        long maximumInputBytes = positiveLong(requestedBounds.get("maximumInputBytes"), "maximumInputBytes");
        long maximumOutputBytes = positiveLong(requestedBounds.get("maximumOutputBytes"), "maximumOutputBytes");
        long effectiveOutputBytes = Math.min(Math.min(maximumOutputBytes, profileMaxOutputBytes), host.maxOutputBytes());

        long sourceOccurrences = resolved.plan().orderedRoleSources().size();
        if (sourceOccurrences > profileMaxClips || sourceOccurrences > host.maxClips()) {
            throw new CanonicalRenderBoundsException("the exact render plan exceeds the profile or host clip limit");
        }
        long durationFrames = resolved.plan().finalDurationFrames();
        long frameRate = resolved.rendererRequest().frameRateNumerator();
        if (durationFrames > profileDurationSeconds * frameRate
                || durationFrames / (double) frameRate > host.maxSeconds()) {
            throw new CanonicalRenderBoundsException("the exact render duration exceeds the profile or host limit");
        }
        if (sourceArtifacts.size() != resolved.sourceSnapshot().artifactVersionRefs().size()) {
            throw new CanonicalRenderBoundsException("the exact render source occurrence list is incomplete");
        }
        long totalSourceBytes = 0;
        for (MediaArtifact artifact : sourceArtifacts) {
            if (artifact.sizeBytes() < 1 || artifact.sizeBytes() > host.maxSourceBytes()) {
                throw new CanonicalRenderBoundsException("an exact render source exceeds the host per-source byte limit");
            }
            try {
                totalSourceBytes = Math.addExact(totalSourceBytes, artifact.sizeBytes());
            } catch (ArithmeticException overflow) {
                throw new CanonicalRenderBoundsException("the exact render source byte total exceeds supported bounds");
            }
        }
        long effectiveInputBytes = Math.min(Math.min(profileTotalInputBytes, host.maxTotalSourceBytes()), maximumInputBytes);
        if (totalSourceBytes > effectiveInputBytes) {
            throw new CanonicalRenderBoundsException("the exact render sources exceed the profile, caller, or host byte budget");
        }
        if (effectiveOutputBytes < 1) {
            throw new CanonicalRenderBoundsException("the selected profile, caller, and host have no usable output budget");
        }
        Map<String, Object> bound = new LinkedHashMap<>(requestedBounds);
        bound.put("effectiveMaximumInputBytes", effectiveInputBytes);
        bound.put("effectiveMaximumOutputBytes", effectiveOutputBytes);
        bound.put("effectiveMaximumDurationFrames", Math.min(
                Math.multiplyExact(profileDurationSeconds, frameRate),
                (long) Math.floor(host.maxSeconds() * frameRate)));
        bound.put("effectiveMaximumSourceBytes", host.maxSourceBytes());
        bound.put("effectiveMaximumClips", Math.min(profileMaxClips, host.maxClips()));
        return Map.copyOf(bound);
    }

    private static Map<?, ?> requireObject(Object value, String field) {
        if (!(value instanceof Map<?, ?> object)) throw new IllegalArgumentException(field + " must be an object");
        return object;
    }

    private static long positiveLong(Object value, String field) {
        long parsed = exactLong(value, field);
        if (parsed < 1) throw new IllegalArgumentException(field + " must be positive");
        return parsed;
    }

    private static long nonNegativeLong(Object value, String field) {
        long parsed = exactLong(value, field);
        if (parsed < 0) throw new IllegalArgumentException(field + " must not be negative");
        return parsed;
    }

    private static final class CanonicalRenderBoundsException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        CanonicalRenderBoundsException(String message) { super(message); }
    }

    private static final class SourceRightsCheckUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        SourceRightsCheckUnavailableException(String message) { super(message); }
        SourceRightsCheckUnavailableException(String message, Throwable cause) { super(message, cause); }
    }

    private static final class CanonicalRenderReplayRightsDeniedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        CanonicalRenderReplayRightsDeniedException(String message) { super(message); }
    }

    private static final class CanonicalRenderReplayRightsUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        CanonicalRenderReplayRightsUnavailableException(String message) { super(message); }
        CanonicalRenderReplayRightsUnavailableException(String message, Throwable cause) { super(message, cause); }
    }

    private static boolean confirmationReceiptMatches(Map<String, Object> persisted, Map<String, Object> current) {
        Map<String, Object> persistedIdentity = new LinkedHashMap<>(persisted);
        Map<String, Object> currentIdentity = new LinkedHashMap<>(current);
        persistedIdentity.remove("observedAt");
        currentIdentity.remove("observedAt");
        return persistedIdentity.equals(currentIdentity);
    }

    private Map<String, Object> canonicalRenderAdmissionAcknowledgment(
            MediaCanonicalJobSubmitRequest request,
            String transportFingerprint,
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            ProcessingJob accepted) {
        return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint,
                resolved.sourceSnapshot().snapshotDigest(), resolved.profile().version(), accepted,
                "NEW_LOGICAL_REQUEST");
    }

    private Map<String, Object> canonicalRenderAdmissionAcknowledgment(
            MediaCanonicalJobSubmitRequest request,
            String transportFingerprint,
            RenderSubmissionSnapshot snapshot,
            ProcessingJob accepted,
            String replayDisposition) {
        return canonicalRenderAdmissionAcknowledgment(request, transportFingerprint,
                snapshot.sourceSnapshot().snapshotDigest(), snapshot.renderProfile(), accepted, replayDisposition);
    }

    private Map<String, Object> canonicalRenderAdmissionAcknowledgment(
            MediaCanonicalJobSubmitRequest request,
            String transportFingerprint,
            String sourceSnapshotDigest,
            RenderProfileVersionRef renderProfile,
            ProcessingJob accepted,
            String replayDisposition) {
        String jobId = accepted.jobId();
        // Job identity and creation time anchor the original durable admission; disposition describes this response.
        String observedAt = accepted.createdAt().toString();
        Map<String, Object> receipt = Map.ofEntries(
                Map.entry("outcome", "REQUEST_ACKNOWLEDGED"),
                Map.entry("operationRef", "media.operation.job.submit.v1"),
                Map.entry("operationVersion", 1),
                Map.entry("requestId", request.requestId()),
                Map.entry("requestFingerprint", transportFingerprint),
                Map.entry("jobId", jobId),
                Map.entry("canonicalStatus", "QUEUED"),
                Map.entry("observationLocation", Map.of(
                        "operationRef", "media.operation-slice.inspect-job",
                        "jobId", jobId,
                        "observedAt", observedAt)),
                Map.entry("replayDisposition", replayDisposition),
                Map.entry("acceptedAt", accepted.createdAt().toString()));
        return Map.ofEntries(
                Map.entry("operationRef", RenderSubmissionSnapshot.OPERATION_REF),
                Map.entry("operationVersion", 1),
                Map.entry("outcome", "REQUEST_ACKNOWLEDGED"),
                Map.entry("requestId", request.requestId()),
                Map.entry("requestFingerprint", transportFingerprint),
                Map.entry("logicalJobId", jobId),
                Map.entry("canonicalStatus", "QUEUED"),
                Map.entry("sourceSnapshotDigest", sourceSnapshotDigest),
                Map.entry("renderProfileRef", renderProfile.profileRef()),
                Map.entry("renderProfileVersionRef", renderProfile.profileVersionRef()),
                Map.entry("durableAdmissionReceipt", receipt));
    }

    private Map<String, Object> canonicalRenderUnknown(
            MediaCanonicalJobSubmitRequest request, String fingerprint, String message) {
        String uncertaintyReason = message == null || message.isBlank()
                ? "canonical submit-render outcome could not be verified"
                : message.length() <= 256 ? message : message.substring(0, 256);
        return Map.of(
                "outcome", "UNKNOWN_OUTCOME",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "observedAt", clock.instant().toString(),
                "uncertaintyReason", uncertaintyReason);
    }

    void requireGeneratedCreativeSources(
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner, AuthenticatedPrincipal authenticated) {
        List<MediaArtifact> artifacts = resolveExactRenderSourceArtifacts(owner.sourceSnapshot(), authenticated);
        MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                owner.profile().version().profileRef(), owner.plan().orderedRoleSources(), artifacts);
    }

    private List<MediaArtifact> resolveExactRenderSourceArtifacts(
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            AuthenticatedPrincipal authenticated) {
        List<RenderSourceArtifactVersionRef> exactRefs = resolved.sourceSnapshot().artifactVersionRefs();
        if (exactRefs.isEmpty() || exactRefs.size() != resolved.plan().orderedRoleSources().size()) {
            throw new IllegalArgumentException("resolved plan source order is incomplete");
        }
        return resolveExactRenderSourceArtifacts(resolved.sourceSnapshot(), authenticated);
    }

    private List<MediaArtifact> resolveExactRenderSourceArtifacts(
            com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot sourceSnapshot,
            AuthenticatedPrincipal authenticated) {
        List<RenderSourceArtifactVersionRef> exactRefs = sourceSnapshot.artifactVersionRefs();
        if (exactRefs.isEmpty()) throw new IllegalArgumentException("render source snapshot is empty");
        List<MediaArtifact> artifacts = new ArrayList<>(exactRefs.size());
        Instant now = clock.instant();
        for (RenderSourceArtifactVersionRef exact : exactRefs) {
            if (!authenticated.tenantId().equals(exact.tenantId())) {
                throw new SecurityException("render source version is outside the authenticated tenant");
            }
            MediaArtifactVersionReference reference = new MediaArtifactVersionReference(
                    exact.artifactId(), exact.versionId());
            MediaArtifact artifact = artifact(authenticated.tenantId(), authenticated.principalId(), reference)
                    .orElseThrow(() -> new IllegalArgumentException("exact render source version is unavailable"));
            if (!artifact.tenantId().equals(exact.tenantId())
                    || !artifact.artifactId().equals(exact.artifactId())
                    || !artifact.versionId().equals(exact.versionId())
                    || !artifact.expiresAt().isAfter(now)) {
                throw new IllegalArgumentException("exact render source version is stale or expired");
            }
            // Validate every persisted class before any durable job or render side effect.
            DataClassification.valueOf(artifact.classification());
            artifacts.add(artifact);
        }
        return List.copyOf(artifacts);
    }

    private List<MediaArtifact> resolveExactRenderSourceArtifacts(
            RenderSubmissionSnapshot snapshot,
            AuthenticatedPrincipal authenticated) {
        return resolveExactRenderSourceArtifacts(snapshot.sourceSnapshot(), authenticated);
    }

    private List<SourceRightsDecisionRef> resolveInitialRenderRights(
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            List<MediaArtifact> sourceArtifacts,
            AuthenticatedPrincipal authenticated,
            String rendererProviderVersion) {
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
            throw new SourceRightsCheckUnavailableException(
                    "current source-rights authority is unavailable");
        }
        List<RenderSourceArtifactVersionRef> exactRefs = resolved.sourceSnapshot().artifactVersionRefs();
        if (exactRefs.size() != sourceArtifacts.size()) {
            throw new IllegalArgumentException("source artifact readback does not match the immutable snapshot");
        }
        String purpose = resolved.sourceRightsRequirements().purpose();
        List<MediaSourceAuthorizationContracts.Request> authorizationRequests = new ArrayList<>(exactRefs.size());
        List<Callable<MediaSourceAuthorizationContracts.Decision>> checks = new ArrayList<>(exactRefs.size());
        for (int index = 0; index < exactRefs.size(); index++) {
            RenderSourceArtifactVersionRef exact = exactRefs.get(index);
            MediaArtifact artifact = sourceArtifacts.get(index);
            if (!artifact.tenantId().equals(exact.tenantId())
                    || !artifact.artifactId().equals(exact.artifactId())
                    || !artifact.versionId().equals(exact.versionId())) {
                throw new IllegalArgumentException("source rights request is not bound to the exact source occurrence");
            }
            MediaSourceAuthorizationContracts.Request authorizationRequest =
                    new MediaSourceAuthorizationContracts.Request(
                            authenticated.tenantId(), authenticated.principalId(), artifact.artifactId(),
                            artifact.version(), artifact.sha256(), RenderSubmissionSnapshot.OPERATION_REF,
                            purpose, MediaDevCompositeRenderRuntime.ENGINE, rendererProviderVersion,
                            ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId());
            authorizationRequests.add(authorizationRequest);
            checks.add(() -> sourceAuthorizationAuthority.resolve(authorizationRequest, authenticated));
        }

        SourceRightsDecisionRef[] references = new SourceRightsDecisionRef[exactRefs.size()];
        Set<String> decisionIdentities = new java.util.HashSet<>();
        runBoundedSourceRightsChecks(checks, (index, decision) -> {
            RenderSourceArtifactVersionRef exact = exactRefs.get(index);
            MediaArtifact artifact = sourceArtifacts.get(index);
            MediaSourceAuthorizationContracts.Request authorizationRequest = authorizationRequests.get(index);
            Evidence evidence = decision == null ? null : decision.evidence();
            if (decision == null || decision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                throw new SourceRightsCheckUnavailableException(
                        "current source-rights authority returned no decision");
            }
            if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || evidence == null || !evidence.matches(authorizationRequest) || !evidence.currentAt(clock)
                    || !artifact.expiresAt().isAfter(clock.instant())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "exact source version is not currently authorized for local rendering");
            }
            SourceRightsDecisionRef reference = new SourceRightsDecisionRef(
                    evidence.authorityId(), evidence.decisionId(), exact, evidence.purpose(),
                    evidence.verifiedAt(), evidence.expiresAt(), evidence.revocationEpoch());
            if (!persistedDecisionMatches(reference, evidence, authenticated, clock.instant())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "source-rights evidence does not match the exact render source");
            }
            String key = reference.authorityId() + "\u0000" + reference.decisionId();
            if (!decisionIdentities.add(key)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "source-rights authority did not issue a distinct decision for every exact source occurrence");
            }
            references[index] = reference;
        });
        Instant validatedAt = clock.instant();
        for (int index = 0; index < references.length; index++) {
            if (!sourceArtifacts.get(index).expiresAt().isAfter(validatedAt)
                    || !references[index].expiresAt().isAfter(validatedAt)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "exact source or rights evidence expired during bounded admission checks");
            }
        }
        return List.copyOf(java.util.Arrays.asList(references));
    }

    private static Map<String, Object> sourceRightsDecisionValue(SourceRightsDecisionRef reference) {
        return Map.of(
                "authorityId", reference.authorityId(),
                "decisionId", reference.decisionId(),
                "exactSourceArtifactVersionRef", Map.of(
                        "tenantId", reference.exactSourceArtifactVersionRef().tenantId(),
                        "artifactId", reference.exactSourceArtifactVersionRef().artifactId(),
                        "versionId", reference.exactSourceArtifactVersionRef().versionId()),
                "purpose", reference.purpose(),
                "verifiedAt", reference.verifiedAt().toString(),
                "expiresAt", reference.expiresAt().toString(),
                "revocationEpoch", reference.revocationEpoch());
    }

    private static List<SourceRightsDecisionRef> decodeSourceRightsDecisionRefs(RenderSubmissionSnapshot snapshot) {
        Map<String, Object> purposeAndRights = snapshot.resolvedPurposeAndRightsDecisionRefs();
        Object raw = purposeAndRights.get("sourceRightsDecisionRefs");
        if (!(raw instanceof List<?> values)
                || values.size() != snapshot.sourceSnapshot().artifactVersionRefs().size()) {
            throw new IllegalArgumentException("accepted render snapshot has incomplete per-source rights references");
        }
        List<SourceRightsDecisionRef> references = new ArrayList<>(values.size());
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> item)
                    || !item.keySet().equals(Set.of("authorityId", "decisionId", "exactSourceArtifactVersionRef",
                            "purpose", "verifiedAt", "expiresAt", "revocationEpoch"))) {
                throw new IllegalArgumentException("accepted render snapshot source-rights reference is malformed");
            }
            if (!(item.get("exactSourceArtifactVersionRef") instanceof Map<?, ?> source)
                    || !source.keySet().equals(Set.of("tenantId", "artifactId", "versionId"))) {
                throw new IllegalArgumentException("accepted source-rights version reference is malformed");
            }
            references.add(new SourceRightsDecisionRef(
                    requiredText(item.get("authorityId"), "rights authorityId"),
                    requiredText(item.get("decisionId"), "rights decisionId"),
                    new RenderSourceArtifactVersionRef(
                            requiredText(source.get("tenantId"), "rights source tenantId"),
                            requiredText(source.get("artifactId"), "rights source artifactId"),
                            requiredText(source.get("versionId"), "rights source versionId")),
                    requiredText(item.get("purpose"), "rights purpose"),
                    Instant.parse(requiredText(item.get("verifiedAt"), "rights verifiedAt")),
                    Instant.parse(requiredText(item.get("expiresAt"), "rights expiresAt")),
                    exactLong(item.get("revocationEpoch"), "rights revocationEpoch")));
        }
        return List.copyOf(references);
    }

    static String renderReplayProviderVersion(
            JobStatus status, RenderSubmissionSnapshot snapshot,
            java.util.function.Supplier<String> currentProviderVersion) {
        // OUTCOME_UNKNOWN can still enter verifier reconciliation, even though its job status is terminal.
        if ((terminal(status) && status != JobStatus.OUTCOME_UNKNOWN)
                || hasAcceptedToolchainIdentity(snapshot)) {
            // For protected jobs the worker remeasures before its local attempt or reconciliation lease.
            return acceptedRenderProviderVersion(snapshot);
        }
        return requireRenderProcessingBinding(snapshot, currentProviderVersion.get());
    }

    private static String requireRenderProcessingBinding(
            RenderSubmissionSnapshot snapshot, String currentProviderVersion) {
        String acceptedProviderVersion = acceptedRenderProviderVersion(snapshot);
        if (!currentProviderVersion.equals(acceptedProviderVersion)) {
            throw new IllegalArgumentException(
                    "accepted render provider binding does not match the configured local renderer");
        }
        return acceptedProviderVersion;
    }

    private static String acceptedRenderProviderVersion(RenderSubmissionSnapshot snapshot) {
        Object raw = snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderProcessingBinding");
        Set<String> providerFields = Set.of(
                "providerId", "providerVersion", "processingBoundary", "processingRegion", "providerRetention");
        if (!(raw instanceof Map<?, ?> binding)
                || !binding.keySet().containsAll(providerFields)
                || (binding.size() != providerFields.size()
                    && (binding.size() != providerFields.size() + 1
                        || !validRenderToolchainIdentity(binding.get("toolchainIdentity"))))
                || !MediaDevCompositeRenderRuntime.ENGINE.equals(binding.get("providerId"))
                || !ProcessingBoundary.LOCAL.name().equals(binding.get("processingBoundary"))
                || !"local".equals(binding.get("processingRegion"))
                || !ProviderDataRetention.NONE.name().equals(binding.get("providerRetention"))) {
            throw new IllegalArgumentException("accepted render provider binding is invalid");
        }
        String version = requiredText(binding.get("providerVersion"), "accepted render provider version");
        if (!version.startsWith("ffmpeg version ") || version.length() <= "ffmpeg version ".length()) {
            throw new IllegalArgumentException("accepted render provider version is invalid");
        }
        return version;
    }

    private static boolean hasAcceptedToolchainIdentity(RenderSubmissionSnapshot snapshot) {
        Object raw = snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderProcessingBinding");
        return raw instanceof Map<?, ?> binding && binding.containsKey("toolchainIdentity");
    }

    private static boolean validRenderToolchainIdentity(Object identity) {
        return identity instanceof Map<?, ?> tools
                && tools.keySet().equals(Set.of("ffmpeg", "ffprobe"))
                && tools.values().stream().allMatch(tool -> tool instanceof Map<?, ?> evidence
                    && evidence.keySet().equals(Set.of(
                            "executableSha256", "buildIdentitySha256", "capabilityEvidenceSha256"))
                    && evidence.values().stream().allMatch(digest -> digest instanceof String text
                        && text.matches("[0-9a-f]{64}")));
    }

    private static void requireCurrentRecorderToolchain(
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            MediaDevCompositeRenderRuntime renderer) {
        String acceptedVersion = acceptedRenderProviderVersion(snapshot);
        Map<?, ?> binding = (Map<?, ?>) snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderProcessingBinding");
        boolean isBound = binding.containsKey("toolchainIdentity");
        if (isBound != renderer.protectedRecorderToolchainConfigured()) {
            throw new IllegalArgumentException("accepted recorder toolchain mode does not match host configuration");
        }
        Object accepted = isBound ? binding.get("toolchainIdentity") : Map.of();
        var current = renderer.measureRecorderToolchain(rendererRequest);
        if (!accepted.equals(current.identity()) || !acceptedVersion.equals(current.providerVersion())) {
            throw new IllegalArgumentException("accepted recorder toolchain does not match current host evidence");
        }
    }

    /** Revalidates every persisted source decision against its exact current source and renderer binding. */
    private void requireCurrentRenderReplayRights(
            RenderSubmissionSnapshot snapshot,
            List<MediaArtifact> sourceArtifacts,
            AuthenticatedPrincipal authenticated,
            String rendererProviderVersion) {
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
            throw new CanonicalRenderReplayRightsUnavailableException(
                    "current source-rights authority is unavailable");
        }
        List<RenderSourceArtifactVersionRef> exactSources = snapshot.sourceSnapshot().artifactVersionRefs();
        List<SourceRightsDecisionRef> references = decodeSourceRightsDecisionRefs(snapshot);
        if (exactSources.isEmpty() || references.size() != exactSources.size()
                || sourceArtifacts.size() != exactSources.size()) {
            throw new CanonicalRenderReplayRightsDeniedException(
                    "stored source-rights decisions do not cover the exact source manifest");
        }
        Object rawPurpose = snapshot.resolvedPurposeAndRightsDecisionRefs().get("purpose");
        if (!(rawPurpose instanceof String purpose) || purpose.isBlank()) {
            throw new CanonicalRenderReplayRightsDeniedException("accepted render purpose is unavailable");
        }

        Set<String> decisionIdentities = new java.util.HashSet<>();
        List<MediaSourceAuthorizationContracts.Request> requests = new ArrayList<>(references.size());
        Instant checkedAt = clock.instant();
        for (int index = 0; index < references.size(); index++) {
            SourceRightsDecisionRef reference = references.get(index);
            RenderSourceArtifactVersionRef exact = exactSources.get(index);
            MediaArtifact artifact = sourceArtifacts.get(index);
            if (!reference.exactSourceArtifactVersionRef().equals(exact)
                    || !reference.purpose().equals(purpose)
                    || !artifact.tenantId().equals(exact.tenantId())
                    || !artifact.artifactId().equals(exact.artifactId())
                    || !artifact.versionId().equals(exact.versionId())
                    || !artifact.expiresAt().isAfter(checkedAt)) {
                throw new CanonicalRenderReplayRightsDeniedException(
                        "stored source-rights decision is not bound to the current exact source occurrence");
            }
            String decisionKey = reference.authorityId() + "\u0000" + reference.decisionId();
            if (!decisionIdentities.add(decisionKey)) {
                throw new CanonicalRenderReplayRightsDeniedException(
                        "stored source-rights decisions are not distinct per source occurrence");
            }
            MediaSourceAuthorizationContracts.Request authorizationRequest =
                    new MediaSourceAuthorizationContracts.Request(
                            authenticated.tenantId(), authenticated.principalId(), artifact.artifactId(),
                            artifact.version(), artifact.sha256(), RenderSubmissionSnapshot.OPERATION_REF,
                            purpose, MediaDevCompositeRenderRuntime.ENGINE, rendererProviderVersion,
                            ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId());
            requests.add(authorizationRequest);
        }

        Evidence[] evidence = new Evidence[references.size()];
        List<Callable<MediaSourceAuthorizationContracts.Decision>> checks = new ArrayList<>(references.size());
        for (SourceRightsDecisionRef reference : references) {
            checks.add(() -> sourceAuthorizationAuthority.revalidatePersistedDecision(reference, authenticated));
        }
        try {
            runBoundedSourceRightsChecks(checks, (index, decision) -> {
                if (decision == null || decision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                    throw new SourceRightsCheckUnavailableException(
                            "source-rights authority returned no current decision");
                }
                if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                        || decision.evidence() == null || !decision.evidence().matches(requests.get(index))) {
                    throw new CanonicalRenderReplayRightsDeniedException(
                            "source-rights decision no longer allows this exact render binding");
                }
                evidence[index] = decision.evidence();
            });
        } catch (SourceRightsCheckUnavailableException unavailable) {
            throw new CanonicalRenderReplayRightsUnavailableException(
                    "source-rights revalidation failed or exceeded its bounded budget", unavailable);
        }
        Instant observedAt = clock.instant();
        for (int index = 0; index < references.size(); index++) {
            if (!sourceArtifacts.get(index).expiresAt().isAfter(observedAt)
                    || !persistedDecisionMatches(references.get(index), evidence[index], authenticated, observedAt)) {
                throw new CanonicalRenderReplayRightsDeniedException(
                        "current source-rights evidence does not match the accepted exact decision");
            }
        }
    }

    private void runBoundedSourceRightsChecks(
            List<Callable<MediaSourceAuthorizationContracts.Decision>> checks,
            java.util.function.BiConsumer<Integer, MediaSourceAuthorizationContracts.Decision> validate) {
        if (checks.isEmpty()) return;
        long budgetNanos = SOURCE_RIGHTS_CHECK_BUDGET.toNanos();
        long startedAt = System.nanoTime();
        long deadline = startedAt + budgetNanos;
        ThreadPoolExecutor executor;
        try {
            executor = sourceRightsExecutor();
        } catch (RejectedExecutionException unavailable) {
            throw new SourceRightsCheckUnavailableException(
                    "source-rights check executor is unavailable", unavailable);
        }
        CompletionService<IndexedSourceRightsDecision> completions =
                new ExecutorCompletionService<>(executor);
        for (int first = 0; first < checks.size(); first += SOURCE_RIGHTS_CHECK_CONCURRENCY) {
            int end = Math.min(checks.size(), first + SOURCE_RIGHTS_CHECK_CONCURRENCY);
            List<Future<IndexedSourceRightsDecision>> futures = new ArrayList<>(end - first);
            boolean batchCompleted = false;
            try {
                for (int index = first; index < end; index++) {
                    final int checkedIndex = index;
                    futures.add(completions.submit(() -> new IndexedSourceRightsDecision(
                            checkedIndex, checks.get(checkedIndex).call())));
                }
                for (int completed = first; completed < end; completed++) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new SourceRightsCheckUnavailableException(
                                "source-rights checks exceeded the 10 second total budget");
                    }
                    Future<IndexedSourceRightsDecision> ready = completions.poll(remaining, TimeUnit.NANOSECONDS);
                    if (ready == null) {
                        throw new SourceRightsCheckUnavailableException(
                                "source-rights checks exceeded the 10 second total budget");
                    }
                    final IndexedSourceRightsDecision result;
                    try {
                        result = ready.get();
                    } catch (ExecutionException | CancellationException failure) {
                        throw new SourceRightsCheckUnavailableException(
                                "source-rights authority call failed", failure.getCause() == null
                                        ? failure : failure.getCause());
                    }
                    validate.accept(result.index(), result.decision());
                }
                batchCompleted = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SourceRightsCheckUnavailableException(
                        "source-rights checks were interrupted", interrupted);
            } catch (RejectedExecutionException saturated) {
                throw new SourceRightsCheckUnavailableException(
                        "source-rights check executor is saturated", saturated);
            } finally {
                if (!batchCompleted) futures.forEach(future -> future.cancel(true));
            }
        }
    }

    private ThreadPoolExecutor sourceRightsExecutor() {
        synchronized (sourceRightsExecutorLifecycle) {
            if (closed.get()) throw new RejectedExecutionException("MediaRuntime is closed");
            if (sourceRightsExecutor == null) {
                sourceRightsExecutor = new ThreadPoolExecutor(
                        SOURCE_RIGHTS_CHECK_CONCURRENCY,
                        SOURCE_RIGHTS_CHECK_CONCURRENCY,
                        30,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(SOURCE_RIGHTS_CHECK_CONCURRENCY),
                        task -> {
                            Thread thread = new Thread(task,
                                    "media-source-rights-" + sourceRightsThreadSequence.incrementAndGet());
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
                sourceRightsExecutor.allowCoreThreadTimeOut(true);
            }
            if (sourceRightsExecutor.isShutdown()) {
                throw new RejectedExecutionException("source-rights check executor is shut down");
            }
            return sourceRightsExecutor;
        }
    }

    private void shutdownSourceRightsExecutor() {
        synchronized (sourceRightsExecutorLifecycle) {
            if (sourceRightsExecutor != null) sourceRightsExecutor.shutdownNow();
        }
    }

    private record IndexedSourceRightsDecision(
            int index, MediaSourceAuthorizationContracts.Decision decision) { }

    private CurrentRightsReadback currentRenderRightsReadback(
            ProcessingJob job,
            ProcessingAttempt attempt,
            RenderSubmissionSnapshot snapshot,
            AuthenticatedPrincipal authenticated,
            List<SourceRightsDecisionRef> references) {
        if (sourceAuthorizationAuthority == null || !sourceAuthorizationAuthority.ready()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    RenderSubmissionSnapshot.OPERATION_REF,
                    "current source-rights authority is unavailable");
        }
        List<RenderSourceArtifactVersionRef> exactSources = snapshot.sourceSnapshot().artifactVersionRefs();
        if (references.size() != exactSources.size()) {
            throw new IllegalArgumentException("current rights readback does not cover every exact render source");
        }
        List<Evidence> evidence = new ArrayList<>(references.size());
        for (SourceRightsDecisionRef reference : references) {
            MediaSourceAuthorizationContracts.Decision decision = sourceAuthorizationAuthority
                    .revalidatePersistedDecision(reference, authenticated);
            if (decision == null || decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || decision.evidence() == null) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "a persisted source-rights decision is no longer current");
            }
            evidence.add(decision.evidence());
        }
        Instant observedAt = clock.instant();
        for (int index = 0; index < references.size(); index++) {
            if (!persistedDecisionMatches(references.get(index), evidence.get(index), authenticated, observedAt)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "current source-rights readback does not match the accepted exact source decision");
            }
        }
        return new CurrentRightsReadback(
                com.ghatana.media.runtime.MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                RenderPurposeBinding.fromSnapshot(snapshot), job.requestId(), job.requestFingerprint(), job.jobId(),
                attempt.attemptNumber(), attempt.fencingToken(), snapshot.sourceSnapshot().snapshotId(),
                snapshot.sourceSnapshot().snapshotDigest(), exactSources, references, snapshot.resolvedPlan(),
                snapshot.renderProfile().profileRef(), snapshot.renderProfile().profileVersionRef(),
                snapshot.outputSlotId());
    }

    private static String requiredText(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return text;
    }

    private static long exactLong(Object value, String field) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException(field + " must be an integer");
        long parsed = number.longValue();
        if (number.doubleValue() != parsed) throw new IllegalArgumentException(field + " must be an integer");
        return parsed;
    }

    private ProcessingJob executeCanonicalRender(
            ProcessingJob accepted,
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            AuthenticatedPrincipal authenticated,
            MediaDevCompositeRenderRuntime compositeRenderOwner,
            List<MediaArtifact> initialSourceArtifacts,
            List<SourceRightsDecisionRef> acceptedRights,
            CanonicalRenderCancellation cancellation) {
        if (accepted.status() != JobStatus.ACCEPTED
                || accepted.jobType() != JobType.RENDER
                || !accepted.requestFingerprint().equals(snapshot.requestFingerprint())) {
            return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
        }
        ProcessingJob latestAccepted = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
        String cancellationRequestId = pendingCanonicalRenderCancellationId(latestAccepted);
        if (latestAccepted.status() == JobStatus.ACCEPTED && cancellationRequestId != null) {
            cancellation.request(cancellationRequestId);
            return markCanonicalRenderCancelledBeforeAttemptNoEffect(latestAccepted, null, cancellationRequestId);
        }
        if (workloadDelegation != null) {
            try {
                requireCurrentWorkloadDelegation(accepted, 1);
            } catch (WorkloadDelegationDeniedException denied) {
                markWorkloadDelegationNoEffect(accepted, "WORKLOAD_DELEGATION_DENIED");
                return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            } catch (RuntimeException unavailable) {
                return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            }
        }
        try {
            requireCurrentRecorderToolchain(snapshot, rendererRequest, compositeRenderOwner);
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_TOOLCHAIN_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    accepted.tenantId(), accepted.jobId(), unavailable.getClass().getSimpleName());
            return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
        }
        Instant renderDeadline = canonicalRenderDeadline(accepted, snapshot);
        Instant leaseExpiry = clock.instant().plus(Duration.ofMinutes(10)).plusSeconds(30);
        Instant deadlineLeaseExpiry = renderDeadline.plusSeconds(30);
        if (deadlineLeaseExpiry.isBefore(leaseExpiry)) leaseExpiry = deadlineLeaseExpiry;
        if (!leaseExpiry.isAfter(clock.instant())) leaseExpiry = clock.instant().plusSeconds(30);
        JobLease lease;
        try {
            lease = jobStore.claim(accepted, "media-recorder-render-" + UUID.randomUUID(), leaseExpiry);
        } catch (RuntimeException claimUnavailable) {
            ProcessingJob current = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            cancellationRequestId = pendingCanonicalRenderCancellationId(current);
            if (current.status() == JobStatus.ACCEPTED && cancellationRequestId != null) {
                cancellation.request(cancellationRequestId);
                return markCanonicalRenderCancelledBeforeAttemptNoEffect(current, null, cancellationRequestId);
            }
            return current;
        }
        if (lease == null) {
            ProcessingJob current = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            cancellationRequestId = pendingCanonicalRenderCancellationId(current);
            if (current.status() == JobStatus.ACCEPTED && cancellationRequestId != null) {
                cancellation.request(cancellationRequestId);
                return markCanonicalRenderCancelledBeforeAttemptNoEffect(current, null, cancellationRequestId);
            }
            return current;
        }

        if (workloadDelegation != null) {
            try {
                requireCurrentWorkloadDelegation(accepted, 1);
            } catch (WorkloadDelegationDeniedException denied) {
                jobStore.release(lease);
                markWorkloadDelegationNoEffect(accepted, "WORKLOAD_DELEGATION_DENIED");
                return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            } catch (RuntimeException unavailable) {
                jobStore.release(lease);
                return jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            }
        }

        Instant startedAt = clock.instant();
        ProcessingJob runningCandidate = new ProcessingJob(
                accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(), "",
                JobType.RENDER, "", JobStatus.RUNNING, accepted.createdAt(), startedAt, null,
                Map.of(), "", accepted.version() + 1, "", accepted.requestFingerprint(),
                accepted.canonicalTargetOperationRef(), accepted.canonicalTargetOperationVersion());
        ProcessingJob beforeAttempt = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
        cancellationRequestId = pendingCanonicalRenderCancellationId(beforeAttempt);
        if (beforeAttempt.status() == JobStatus.ACCEPTED && cancellationRequestId != null) {
            cancellation.request(cancellationRequestId);
            return markCanonicalRenderCancelledBeforeAttemptNoEffect(beforeAttempt, lease, cancellationRequestId);
        }
        final AttemptStart claim;
        try {
            claim = jobStore.startRenderAttempt(accepted, runningCandidate, lease, 1,
                    accepted.requestFingerprint(), snapshot.outputSlotId());
        } catch (RuntimeException startUnavailable) {
            ProcessingJob current = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            cancellationRequestId = pendingCanonicalRenderCancellationId(current);
            if (current.status() == JobStatus.ACCEPTED && cancellationRequestId != null) {
                cancellation.request(cancellationRequestId);
                return markCanonicalRenderCancelledBeforeAttemptNoEffect(current, lease, cancellationRequestId);
            }
            jobStore.release(lease);
            return current;
        }
        ProcessingJob running = claim.running();
        ProcessingAttempt attempt = claim.attempt();
        java.util.function.BooleanSupplier currentRenderFence = () -> jobStore.leaseValid(lease)
                && clock.instant().isBefore(renderDeadline)
                && workloadDelegationCurrent(running, attempt);
        List<SourceRightsDecisionRef> rights = acceptedRights.isEmpty()
                ? decodeSourceRightsDecisionRefs(snapshot) : List.copyOf(acceptedRights);

        ProcessingJob cancellationBeforeDispatch = finalizeCanonicalRenderCancellationIfRequested(
                running, attempt, lease, cancellation);
        if (cancellationBeforeDispatch != null) return cancellationBeforeDispatch;

        if (workloadDelegation != null) {
            try {
                requireCurrentWorkloadDelegation(running, attempt.attemptNumber());
            } catch (WorkloadDelegationDeniedException denied) {
                ProcessingJob cancelled = finalizeCanonicalRenderCancellationIfRequested(
                        running, attempt, lease, cancellation);
                if (cancelled != null) return cancelled;
                return markRenderPreDispatchNoEffect(running, attempt, lease,
                        "WORKLOAD_DELEGATION_DENIED");
            } catch (RuntimeException unavailable) {
                ProcessingJob cancelled = finalizeCanonicalRenderCancellationIfRequested(
                        running, attempt, lease, cancellation);
                if (cancelled != null) return cancelled;
                // No renderer has been entered. The store still requires the durable
                // DISPATCH_INTENDED fence before it can prove no effect.
                return markRenderPreDispatchNoEffect(running, attempt, lease,
                        "WORKLOAD_DELEGATION_UNAVAILABLE_BEFORE_DISPATCH");
            }
        }

        if (!currentRenderFence.getAsBoolean()) {
            ProcessingJob cancelled = finalizeCanonicalRenderCancellationIfRequested(
                    running, attempt, lease, cancellation);
            if (cancelled != null) return cancelled;
            return markRenderPreDispatchNoEffect(running, attempt, lease,
                    jobStore.leaseValid(lease) && clock.instant().isBefore(renderDeadline)
                            ? "WORKLOAD_DELEGATION_NOT_CURRENT_BEFORE_DISPATCH"
                            : "RENDER_DEADLINE_EXCEEDED_BEFORE_DISPATCH");
        }

        // This first fresh check is deliberately before entering the renderer. A denied/revoked source therefore
        // has a durable claim but a proven no-effect finality, and cannot be mistaken for an ambiguous mux.
        List<MediaArtifact> sourceArtifacts;
        try {
            sourceArtifacts = initialSourceArtifacts.isEmpty()
                    ? resolveExactRenderSourceArtifacts(snapshot, authenticated)
                    : List.copyOf(initialSourceArtifacts);
            currentRenderRightsReadback(running, attempt, snapshot, authenticated, rights);
            if (!currentRenderFence.getAsBoolean()) {
                ProcessingJob cancelled = finalizeCanonicalRenderCancellationIfRequested(
                        running, attempt, lease, cancellation);
                if (cancelled != null) return cancelled;
                return markRenderPreDispatchNoEffect(running, attempt, lease,
                        jobStore.leaseValid(lease) && clock.instant().isBefore(renderDeadline)
                                ? "WORKLOAD_DELEGATION_NOT_CURRENT_BEFORE_DISPATCH"
                                : "RENDER_DEADLINE_EXCEEDED_BEFORE_DISPATCH");
            }
        } catch (RuntimeException deniedBeforeRender) {
            ProcessingJob cancelled = finalizeCanonicalRenderCancellationIfRequested(
                    running, attempt, lease, cancellation);
            if (cancelled != null) return cancelled;
            return markRenderPreDispatchNoEffect(running, attempt, lease,
                    "RENDER_SOURCE_NOT_CURRENT");
        }

        AtomicBoolean renderEncoderDispatched = new AtomicBoolean();
        try (MediaDevCompositeRenderRuntime.VerifiedRenderOutput output =
                     compositeRenderOwner.renderVerifiedOutput(
                             claim, snapshot, rendererRequest,
                             currentRenderFence,
                             () -> currentRenderRightsReadback(running, attempt, snapshot, authenticated, rights),
                             () -> {
                                 if (workloadDelegation != null) {
                                     requireCurrentWorkloadDelegation(running, attempt.attemptNumber());
                                 }
                                 jobStore.markRenderDispatched(running, attempt, lease);
                                 renderEncoderDispatched.set(true);
                             }, authenticated, cancellation.signal)) {
            if (cancellation.signal.isCancelled()) {
                throw new MediaDevSpeechRuntime.SpeechRefusedException(409, "RENDER_CANCELLED",
                        "the render was cancelled before output registration");
            }
            if (!currentRenderFence.getAsBoolean()) {
                throw new IllegalStateException("recorder render lease fence was superseded");
            }
            CurrentRightsReadback registrationRights = currentRenderRightsReadback(
                    running, attempt, snapshot, authenticated, rights);
            sourceArtifacts = resolveExactRenderSourceArtifacts(snapshot, authenticated);
            Instant registrationAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            RenderOutputRegistrationPolicy outputPolicy = deriveRenderOutputRegistrationPolicy(
                    rendererRequest.profile(), sourceArtifacts, registrationRights.sourceRightsDecisionRefs(),
                    snapshot.sourceSnapshot().artifactVersionRefs(), registrationAt);

            Map<String, Object> lineage = canonicalRenderOutputMetadata(
                    running, attempt, snapshot, rendererRequest, acceptedRenderProviderVersion(snapshot),
                    output.verification(), output.sha256(), output.sizeBytes());
            if (cancellation.signal.isCancelled()) {
                throw new MediaDevSpeechRuntime.SpeechRefusedException(409, "RENDER_CANCELLED",
                        "the render was cancelled before output registration");
            }
            RegisteredRenderArtifact playable = registerRenderFile(
                    running, snapshot, null,
                    output.file(), output.sha256(), output.sizeBytes(), "video/mp4", "mp4",
                    "recording-" + safeArtifactName(running.jobId()) + ".mp4",
                    outputPolicy, lineage, attempt, false, currentRenderFence);

            List<CompanionArtifactFinalizationEvidence> companionEvidence = new ArrayList<>();
            Optional<com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion>
                    verifiedCompanion = output.captionCompanion();
            if (snapshot.requiredCompanionArtifacts().isEmpty()) {
                if (verifiedCompanion.isPresent()) {
                    throw new IllegalStateException("renderer produced an unrequested caption companion");
                }
            } else {
                var companion = verifiedCompanion.orElseThrow(() ->
                        new IllegalStateException("renderer omitted the required caption WebVTT companion"));
                if (cancellation.signal.isCancelled()) {
                    throw new MediaDevSpeechRuntime.SpeechRefusedException(409, "RENDER_CANCELLED",
                            "the render was cancelled before companion registration");
                }
                Map<String, Object> companionMetadata = new LinkedHashMap<>(lineage);
                companionMetadata.put("companionKind", companion.kind().name());
                companionMetadata.put("companionArtifact", companion.toJsonValue());
                companionMetadata.put("outputSha256", companion.sha256());
                companionMetadata.put("playableOutputSha256", output.sha256());
                RegisteredRenderArtifact sidecar = registerRenderFile(
                        running, snapshot, companion.kind(), output.captionCompanionFile(),
                        companion.sha256(), companion.sizeBytes(), "text/vtt", "vtt",
                        "recording-" + safeArtifactName(running.jobId()) + ".vtt",
                        outputPolicy, companionMetadata, attempt, true, currentRenderFence);
                companionEvidence.add(new CompanionArtifactFinalizationEvidence(
                        companion, MediaArtifactVersionReference.from(sidecar.artifact()),
                        companion.sha256(), sidecar.uploadReceiptIdentity()));
            }

            if (!currentRenderFence.getAsBoolean()) {
                throw new IllegalStateException("recorder render lease fence was superseded before finalization");
            }
            CurrentRightsReadback finalRights = currentRenderRightsReadback(
                    running, attempt, snapshot, authenticated, rights);
            if (!finalRights.currentAt(clock.instant())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        RenderSubmissionSnapshot.OPERATION_REF,
                        "source rights expired before recorder finalization");
            }
            if (workloadDelegation != null) {
                requireCurrentWorkloadDelegation(running, attempt.attemptNumber());
            }
            if (cancellation.signal.isCancelled()) {
                throw new MediaDevSpeechRuntime.SpeechRefusedException(409, "RENDER_CANCELLED",
                        "the render was cancelled before durable finalization");
            }
            Object independentDecode = output.verification().get("independentDecodePassed");
            Object profileProbe = output.verification().get("profileProbePassed");
            if (!Boolean.TRUE.equals(independentDecode) || !Boolean.TRUE.equals(profileProbe)) {
                throw new IllegalStateException("verified output is missing independent decode/profile probe evidence");
            }
            String probeDigest = sha256Hex(MediaJobRequestFingerprint.canonicalJson(Map.of(
                    "verification", output.verification(),
                    "artifactSha256", output.sha256(),
                    "requestId", running.requestId(),
                    "requestFingerprint", running.requestFingerprint(),
                    "attemptNumber", attempt.attemptNumber(),
                    "fencingToken", attempt.fencingToken())));
            DecoderProbeEvidence probeEvidence = new DecoderProbeEvidence(
                    "media.recorder.decoder-probe.v1:" + probeDigest,
                    running.requestId(), running.requestFingerprint(), running.jobId(),
                    attempt.attemptNumber(), attempt.fencingToken(), snapshot.sourceSnapshot().snapshotId(),
                    snapshot.sourceSnapshot().snapshotDigest(), snapshot.sourceSnapshot().artifactVersionRefs(),
                    snapshot.resolvedPlan(), snapshot.renderProfile().profileRef(),
                    snapshot.renderProfile().profileVersionRef(), snapshot.outputSlotId(),
                    MediaArtifactVersionReference.from(playable.artifact()), output.sha256(),
                    true, true, clock.instant());
            FinalizationEvidence finalization = new FinalizationEvidence(
                    MediaArtifactVersionReference.from(playable.artifact()), output.sha256(),
                    playable.uploadReceiptIdentity(), probeEvidence, finalRights, companionEvidence);
            ProcessingJob completedCandidate = new ProcessingJob(
                    running.jobId(), running.requestId(), running.tenantId(), running.principalId(), "",
                    JobType.RENDER, "", JobStatus.COMPLETED, running.createdAt(), running.startedAt(),
                    clock.instant(), Map.of(), "", running.version() + 1, "", running.requestFingerprint(),
                    running.canonicalTargetOperationRef(), running.canonicalTargetOperationVersion());
            MediaLifecycleEvent completedEvent = lifecycleEvent(
                    running, completedCandidate, outputPolicy.classification().name());
            if (!currentRenderFence.getAsBoolean()) {
                throw new IllegalStateException("recorder render deadline expired before durable finalization");
            }
            if (isJ18MultitrackProfile(snapshot)) {
                jobStore.commitJ18MultitrackRenderFinalOutcome(
                        running, attempt, lease, finalization, completedEvent);
            } else {
                jobStore.commitRecorderRenderFinalOutcome(running, attempt, lease, finalization, completedEvent);
            }
            if (workloadDelegation != null) {
                requireCurrentWorkloadDelegation(running, attempt.attemptNumber());
            }
            ProcessingJob committed = jobStore.find(running.tenantId(), running.jobId()).orElseThrow(
                    () -> new IllegalStateException("completed recorder render job could not be read back"));
            if (isJ18MultitrackProfile(snapshot)) {
                Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> result =
                        jobStore.findJ18MultitrackRenderResult(running.tenantId(), running.jobId());
                if (committed.status() != JobStatus.COMPLETED || result.isEmpty()
                        || !j18ResultMatchesAcceptedSnapshot(committed, snapshot, result.orElseThrow())) {
                    throw new IllegalStateException("canonical J18 final result failed exact durable readback");
                }
                J18MultitrackRenderReadback currentReadback =
                        readJ18MultitrackRenderResult(running.jobId(), authenticated);
                if (currentReadback.disposition() != J18MultitrackRenderReadbackDisposition.PUBLISHED
                        || currentReadback.result().isEmpty()) {
                    audit.warn("MEDIA_CANONICAL_J18_RENDER_COMMITTED_NOT_CURRENTLY_PUBLISHED tenantId={} jobId={} disposition={}",
                            running.tenantId(), running.jobId(), currentReadback.disposition().name());
                }
            } else {
                Optional<RecorderRenderResult> result = jobStore.findRecorderRenderResult(
                        running.tenantId(), running.jobId());
                if (committed.status() != JobStatus.COMPLETED || result.isEmpty()
                        || !recorderResultMatchesJob(committed, result.orElseThrow())) {
                    throw new IllegalStateException("canonical recorder final result failed exact durable readback");
                }
                RecorderRenderReadback currentReadback = readRecorderRenderResult(running.jobId(), authenticated);
                if (currentReadback.disposition() != RecorderRenderReadbackDisposition.PUBLISHED
                        || currentReadback.result().isEmpty()) {
                    audit.warn("MEDIA_CANONICAL_RENDER_COMMITTED_NOT_CURRENTLY_PUBLISHED tenantId={} jobId={} disposition={}",
                            running.tenantId(), running.jobId(), currentReadback.disposition().name());
                }
            }
            return committed;
        } catch (RuntimeException ambiguous) {
            ProcessingJob current = jobStore.find(running.tenantId(), running.jobId()).orElse(running);
            if (current.status() == JobStatus.COMPLETED) return current;
            Map<String, Object> cancellationRequest = canonicalCancellationRequest(current.result());
            cancellationRequestId = cancellation.cancellationRequestId();
            if (isExplicitRenderCancellation(ambiguous)
                    && cancellation.wasRequestedBy(cancellationRequestId)
                    && cancellationRequest != null
                    && cancellationRequestId.equals(cancellationRequest.get("requestId"))) {
                return markRenderCancelledNoEffect(current, attempt, lease, cancellationRequestId);
            }
            if (cancellation.wasRequestedBy(cancellationRequestId)
                    && MediaDevCompositeRenderRuntime.hasUnconfirmedCancellationCleanup(ambiguous)) {
                audit.warn("MEDIA_CANONICAL_RENDER_CANCELLATION_CLEANUP_UNCONFIRMED tenantId={} jobId={} reason=TEMP_WORKSPACE_REMAINS",
                        current.tenantId(), current.jobId());
            }
            String preDispatchBudgetFailure = !renderEncoderDispatched.get()
                    ? canonicalRenderPreDispatchBudgetFailure(ambiguous) : null;
            if (preDispatchBudgetFailure != null) {
                return markRenderPreDispatchNoEffect(current, attempt, lease, preDispatchBudgetFailure);
            }
            String preDispatchRightsFailure = !renderEncoderDispatched.get()
                    ? canonicalRenderPreDispatchRightsFailure(ambiguous) : null;
            if (preDispatchRightsFailure != null) {
                // The store also requires the durable DISPATCH_INTENDED state. A raced or
                // uncertain dispatch marker cannot be converted to a no-effect result.
                return markRenderPreDispatchNoEffect(current, attempt, lease, preDispatchRightsFailure);
            }
            String preDispatchInputFailure = !renderEncoderDispatched.get()
                    ? canonicalRenderPreDispatchInputFailure(ambiguous) : null;
            if (preDispatchInputFailure != null) {
                return markRenderPreDispatchNoEffect(current, attempt, lease, preDispatchInputFailure);
            }
            String preDispatchWorkloadFailure = !renderEncoderDispatched.get()
                    ? canonicalRenderPreDispatchWorkloadFailure(ambiguous) : null;
            if (preDispatchWorkloadFailure != null) {
                return markRenderPreDispatchNoEffect(current, attempt, lease, preDispatchWorkloadFailure);
            }
            String preDispatchRefusal = !renderEncoderDispatched.get()
                    ? canonicalRenderPreDispatchRefusal(ambiguous) : null;
            if (preDispatchRefusal != null) {
                // The durable attempt fence must still prove the encoder was never dispatched.
                return markRenderPreDispatchNoEffect(current, attempt, lease, preDispatchRefusal);
            }
            return markRenderOutcomeUnknown(current, attempt, lease, ambiguous);
        } finally {
            jobStore.release(lease);
        }
    }

    static String canonicalRenderPreDispatchWorkloadFailure(Throwable failure) {
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof WorkloadDelegationDeniedException) return "WORKLOAD_DELEGATION_DENIED";
            if (current instanceof WorkloadDelegationConflictException) return "WORKLOAD_DELEGATION_CONFLICT";
            if (current instanceof WorkloadDelegationUnavailableException) {
                return "WORKLOAD_DELEGATION_UNAVAILABLE_BEFORE_DISPATCH";
            }
        }
        return null;
    }

    static String canonicalRenderPreDispatchRefusal(Throwable failure) {
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                    && refused.status() >= 400 && refused.status() <= 599
                    && refused.code() != null && refused.code().matches("[A-Z][A-Z0-9_]{0,63}")) {
                return refused.code();
            }
        }
        return null;
    }

    private static String canonicalRenderPreDispatchBudgetFailure(Throwable failure) {
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                    && ("RENDER_SPACE_BUDGET".equals(refused.code())
                    || "STAGING_BUDGET_EXCEEDED".equals(refused.code()))) {
                return refused.code();
            }
        }
        return null;
    }

    static String canonicalRenderPreDispatchRightsFailure(Throwable failure) {
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                    && Set.of("RIGHTS_DECISION_DENIED", "RIGHTS_AUTHORITY_UNAVAILABLE", "RIGHTS_DECISION_STALE")
                            .contains(refused.code())) {
                return refused.code();
            }
        }
        return null;
    }

    static String canonicalRenderPreDispatchInputFailure(Throwable failure) {
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                    && Set.of("SOURCE_NOT_DECODABLE", "TRIM_OUT_OF_RANGE", "RENDER_LIMIT_EXCEEDED")
                            .contains(refused.code())) {
                return refused.code();
            }
        }
        return null;
    }

    private static Instant canonicalRenderDeadline(ProcessingJob job, RenderSubmissionSnapshot snapshot) {
        long maximumDurationMs = positiveLong(
                requireObject(snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderExecutionBounds"),
                        "renderExecutionBounds").get("maximumDurationMs"),
                "renderExecutionBounds.maximumDurationMs");
        return job.createdAt().plusMillis(maximumDurationMs);
    }

    /**
     * Reconciles only outputs left by the exact original LOCAL_RENDER attempt. Missing or mismatched receipts,
     * stale rights, or a failed independent decode leave the job OUTCOME_UNKNOWN; this path never starts a new render.
     */
    private ProcessingJob reconcileUnknownCanonicalRender(
            ProcessingJob unknown,
            MediaCanonicalRecorderRenderPlanResolver.Resolved resolved,
            AuthenticatedPrincipal authenticated,
            MediaDevCompositeRenderRuntime compositeRenderOwner) {
        ProcessingJob current = jobStore.find(unknown.tenantId(), unknown.jobId()).orElse(unknown);
        if (current.status() != JobStatus.OUTCOME_UNKNOWN
                || current.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(current.canonicalTargetOperationRef())) {
            return current;
        }
        ProcessingAttempt attempt;
        RenderSubmissionSnapshot snapshot;
        try {
            attempt = jobStore.findProcessingAttempt(current.tenantId(), current.jobId(), 1).orElse(null);
            snapshot = jobStore.findRenderSubmissionSnapshot(current.tenantId(), current.jobId()).orElse(null);
            if (attempt == null || snapshot == null
                    || attempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                    || attempt.finality() != AttemptFinality.UNKNOWN
                    || !attempt.tenantId().equals(current.tenantId())
                    || !attempt.jobId().equals(current.jobId())
                    || !attempt.requestId().equals(current.requestId())
                    || !attempt.requestFingerprint().equals(current.requestFingerprint())
                    || !attempt.outputSlotId().equals(snapshot.outputSlotId())
                    || !snapshot.requestId().equals(current.requestId())
                    || !snapshot.requestFingerprint().equals(current.requestFingerprint())
                    || !snapshot.sourceSnapshot().equals(resolved.sourceSnapshot())
                    || !snapshot.resolvedPlan().equals(resolved.planVersion())
                    || !snapshot.renderProfile().equals(resolved.profile().version())) {
                return current;
            }
            if (workloadDelegation != null) {
                requireCurrentWorkloadDelegation(current, attempt.attemptNumber());
            }
            requireCurrentRecorderToolchain(snapshot, resolved.rendererRequest(), compositeRenderOwner);
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_INPUT_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    current.tenantId(), current.jobId(), unavailable.getClass().getSimpleName());
            return current;
        }

        Instant renderDeadline;
        try {
            renderDeadline = canonicalRenderDeadline(current, snapshot);
        } catch (RuntimeException invalidBounds) {
            return current;
        }
        if (!clock.instant().isBefore(renderDeadline)) return current;

        JobLease reconciliationLease;
        try {
            Instant reconciliationLeaseExpiry = clock.instant().plus(Duration.ofMinutes(10)).plusSeconds(30);
            Instant renderDeadlineLeaseExpiry = renderDeadline.plusSeconds(30);
            if (renderDeadlineLeaseExpiry.isBefore(reconciliationLeaseExpiry)) {
                reconciliationLeaseExpiry = renderDeadlineLeaseExpiry;
            }
            reconciliationLease = jobStore.claimUnknownRecorderRenderReconciliation(
                    current, "media-recorder-render-reconcile-" + UUID.randomUUID(),
                    reconciliationLeaseExpiry);
        } catch (RuntimeException unavailable) {
            return jobStore.find(current.tenantId(), current.jobId()).orElse(current);
        }
        if (reconciliationLease == null) {
            if (!config.productionLike()) {
                audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_NOT_CLAIMED tenantId={} jobId={} stage=claim",
                        current.tenantId(), current.jobId());
            }
            return current;
        }
        java.util.function.BooleanSupplier currentReconciliationFence = () ->
                jobStore.unknownRecorderRenderReconciliationLeaseValid(reconciliationLease)
                        && clock.instant().isBefore(renderDeadline)
                        && workloadDelegationCurrent(current, attempt);

        Path stagedMp4 = null;
        Path stagedCaption = null;
        String reconciliationStage = "fence";
        boolean reconciled = false;
        try {
            if (!currentReconciliationFence.getAsBoolean()) return current;
            reconciliationStage = "rights-evidence";
            List<SourceRightsDecisionRef> rights = decodeSourceRightsDecisionRefs(snapshot);
            List<MediaArtifact> sourceArtifacts = resolveExactRenderSourceArtifacts(snapshot, authenticated);
            CurrentRightsReadback currentRights = currentRenderRightsReadback(
                    current, attempt, snapshot, authenticated, rights);
            if (!currentRights.currentAt(clock.instant())) return current;

            reconciliationStage = "primary-upload-receipt";
            var primary = findVerifiedRenderUploadReceipt(current, attempt, snapshot, null).orElse(null);
            if (primary == null) return current;
            reconciliationStage = "caption-upload-receipt";
            Optional<VerifiedRenderUploadReceipt> captionReceipt;
            if (snapshot.requiredCompanionArtifacts().isEmpty()) {
                captionReceipt = findVerifiedRenderUploadReceipt(
                        current, attempt, snapshot, RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR);
                if (captionReceipt.isPresent()) return current;
            } else {
                RequiredCompanionArtifact requirement = snapshot.requiredCompanionArtifacts().getFirst();
                captionReceipt = findVerifiedRenderUploadReceipt(current, attempt, snapshot, requirement.kind());
                if (captionReceipt.isEmpty()) return current;
            }

            reconciliationStage = "primary-upload-policy";
            Map<?, ?> storedVerification = requireObject(
                    primary.receipt().session().metadata().get("verification"), "stored output verification");
            String providerVersion = acceptedRenderProviderVersion(snapshot);
            long effectiveOutputBudget = MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(
                    snapshot, resolved.rendererRequest().maxOutputBytes(), compositeRenderOwner.config().maxOutputBytes());
            String outputName = "recording-" + safeArtifactName(current.jobId()) + ".mp4";
            if (!primary.receipt().session().fileName().equals(outputName)
                    || !primary.receipt().session().contentType().equals("video/mp4")
                    || primary.artifact().sizeBytes() > effectiveOutputBudget) {
                return current;
            }
            Instant registrationAt = primary.receipt().session().expiresAt()
                    .minus(primary.receipt().session().retention());
            RenderOutputRegistrationPolicy outputPolicy = deriveRenderOutputRegistrationPolicy(
                    resolved.profile(), sourceArtifacts, rights, snapshot.sourceSnapshot().artifactVersionRefs(), registrationAt);
            if (!primary.receipt().session().classification().equals(outputPolicy.classification().name())
                    || !primary.receipt().session().expiresAt().equals(outputPolicy.expiresAt())
                    || !primary.receipt().session().retention().equals(outputPolicy.retention())
                    || !primary.artifact().classification().equals(outputPolicy.classification().name())
                    || !primary.artifact().expiresAt().equals(outputPolicy.expiresAt())) {
                return current;
            }

            reconciliationStage = "stage-registered-output-bytes";
            stagedMp4 = stageRegisteredRenderArtifact(current, primary.artifact(), effectiveOutputBudget);
            if (captionReceipt.isPresent()) {
                var receipt = captionReceipt.orElseThrow();
                MediaArtifact artifact = receipt.artifact();
                if (!receipt.receipt().session().fileName().equals("recording-" + safeArtifactName(current.jobId()) + ".vtt")
                        || !receipt.receipt().session().contentType().equals("text/vtt")
                        || !receipt.receipt().session().classification().equals(outputPolicy.classification().name())
                        || !receipt.receipt().session().expiresAt().equals(outputPolicy.expiresAt())
                        || !receipt.receipt().session().retention().equals(outputPolicy.retention())
                        || !artifact.classification().equals(outputPolicy.classification().name())
                        || !artifact.expiresAt().equals(outputPolicy.expiresAt())) {
                    return current;
                }
                stagedCaption = stageRegisteredRenderArtifact(current, artifact,
                        effectiveOutputBudget);
            }

            reconciliationStage = "independent-output-verification";
            MediaDevCompositeRenderRuntime.RevalidatedRenderOutputEvidence verified =
                    compositeRenderOwner.revalidateRegisteredOutput(snapshot, resolved.rendererRequest(),
                            authenticated.principalId(), stagedMp4, Optional.ofNullable(stagedCaption),
                            currentReconciliationFence, authenticated);
            if (!verified.requestId().equals(current.requestId())
                    || !verified.requestFingerprint().equals(current.requestFingerprint())
                    || !verified.resolvedPlan().equals(snapshot.resolvedPlan())
                    || !verified.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                    || !verified.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                    || !verified.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                    || !verified.renderProfile().equals(snapshot.renderProfile())
                    || !verified.outputSlotId().equals(snapshot.outputSlotId())
                    || !verified.sha256().equals(primary.artifact().sha256())
                    || verified.sizeBytes() != primary.artifact().sizeBytes()
                    || !Boolean.TRUE.equals(verified.verification().get("independentDecodePassed"))
                    || !Boolean.TRUE.equals(verified.verification().get("profileProbePassed"))
                    || !sameCanonicalMetadata(verified.verification(), storedVerification)) {
                return current;
            }
            reconciliationStage = "primary-metadata-match";
            Map<String, Object> expectedOutputMetadata = canonicalRenderOutputMetadata(
                    current, attempt, snapshot, resolved.rendererRequest(), providerVersion,
                    verified.verification(), verified.sha256(), verified.sizeBytes());
            if (!sameCanonicalMetadata(primary.receipt().session().metadata(), expectedOutputMetadata)
                    || !sameCanonicalMetadata(primary.artifact().metadata(), expectedOutputMetadata)) {
                return current;
            }

            reconciliationStage = "companion-metadata-match";
            List<CompanionArtifactFinalizationEvidence> companionEvidence = new ArrayList<>();
            if (snapshot.requiredCompanionArtifacts().isEmpty()) {
                if (verified.captionCompanion().isPresent()) return current;
            } else {
                var requirement = snapshot.requiredCompanionArtifacts().getFirst();
                var companion = verified.captionCompanion().orElse(null);
                var receipt = captionReceipt.orElseThrow();
                MediaArtifact artifact = receipt.artifact();
                if (companion == null
                        || companion.kind() != requirement.kind()
                        || !companion.expectedOutputSlotRef().equals(requirement.expectedOutputSlotRef())
                        || !companion.exactOrderedCaptionSourceVersionRefs().equals(
                                requirement.exactOrderedCaptionSourceVersionRefs())
                        || !companion.timingBinding().equals(requirement.timingBinding())
                        || !companion.sha256().equals(artifact.sha256())
                        || companion.sizeBytes() != artifact.sizeBytes()) {
                    return current;
                }
                Map<String, Object> expectedCompanionMetadata = new LinkedHashMap<>(expectedOutputMetadata);
                expectedCompanionMetadata.put("companionKind", companion.kind().name());
                expectedCompanionMetadata.put("companionArtifact", companion.toJsonValue());
                expectedCompanionMetadata.put("outputSha256", companion.sha256());
                expectedCompanionMetadata.put("playableOutputSha256", verified.sha256());
                Map<String, Object> immutableCompanionMetadata = Map.copyOf(expectedCompanionMetadata);
                if (!sameCanonicalMetadata(receipt.receipt().session().metadata(), immutableCompanionMetadata)
                        || !sameCanonicalMetadata(artifact.metadata(), immutableCompanionMetadata)) {
                    return current;
                }
                companionEvidence.add(new CompanionArtifactFinalizationEvidence(
                        companion, MediaArtifactVersionReference.from(artifact), artifact.sha256(),
                        receiptIdentity(receipt.receipt())));
            }

            reconciliationStage = "final-rights-readback";
            if (!currentReconciliationFence.getAsBoolean()) return current;
            CurrentRightsReadback finalRights = currentRenderRightsReadback(
                    current, attempt, snapshot, authenticated, rights);
            if (!finalRights.currentAt(clock.instant())) return current;
            String probeDigest = sha256Hex(MediaJobRequestFingerprint.canonicalJson(Map.of(
                    "verification", verified.verification(),
                    "artifactSha256", verified.sha256(),
                    "requestId", current.requestId(),
                    "requestFingerprint", current.requestFingerprint(),
                    "attemptNumber", attempt.attemptNumber(),
                    "fencingToken", attempt.fencingToken())));
            DecoderProbeEvidence probeEvidence = new DecoderProbeEvidence(
                    "media.recorder.decoder-probe.v1:" + probeDigest,
                    current.requestId(), current.requestFingerprint(), current.jobId(),
                    attempt.attemptNumber(), attempt.fencingToken(), snapshot.sourceSnapshot().snapshotId(),
                    snapshot.sourceSnapshot().snapshotDigest(), snapshot.sourceSnapshot().artifactVersionRefs(),
                    snapshot.resolvedPlan(), snapshot.renderProfile().profileRef(),
                    snapshot.renderProfile().profileVersionRef(), snapshot.outputSlotId(),
                    MediaArtifactVersionReference.from(primary.artifact()), verified.sha256(), true, true, clock.instant());
            FinalizationEvidence finalization = new FinalizationEvidence(
                    MediaArtifactVersionReference.from(primary.artifact()), verified.sha256(),
                    receiptIdentity(primary.receipt()), probeEvidence, finalRights, companionEvidence);
            ProcessingJob completedCandidate = new ProcessingJob(
                    current.jobId(), current.requestId(), current.tenantId(), current.principalId(), "",
                    JobType.RENDER, "", JobStatus.COMPLETED, current.createdAt(), current.startedAt(),
                    clock.instant(), Map.of(), "", current.version() + 1, "", current.requestFingerprint(),
                    current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
            if (!currentReconciliationFence.getAsBoolean()) return current;
            reconciliationStage = "commit-finality";
            MediaLifecycleEvent completedEvent =
                    lifecycleEvent(current, completedCandidate, outputPolicy.classification().name());
            if (isJ18MultitrackProfile(snapshot)) {
                jobStore.commitReconciledJ18MultitrackRenderFinalOutcome(
                        current, attempt, reconciliationLease, finalization, completedEvent);
            } else {
                jobStore.commitReconciledRecorderRenderFinalOutcome(
                        current, attempt, reconciliationLease, finalization, completedEvent);
            }
            reconciliationStage = "completed-readback";
            ProcessingJob completed = jobStore.find(current.tenantId(), current.jobId()).orElseThrow();
            if (isJ18MultitrackProfile(snapshot)) {
                Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> result =
                        jobStore.findJ18MultitrackRenderResult(current.tenantId(), current.jobId());
                if (completed.status() != JobStatus.COMPLETED || result.isEmpty()
                        || !j18ResultMatchesAcceptedSnapshot(completed, snapshot, result.orElseThrow())) {
                    throw new IllegalStateException("reconciled J18 result failed exact durable readback");
                }
                J18MultitrackRenderReadback currentReadback =
                        readJ18MultitrackRenderResult(current.jobId(), authenticated);
                if (currentReadback.disposition() != J18MultitrackRenderReadbackDisposition.PUBLISHED
                        || currentReadback.result().isEmpty()) {
                    audit.warn("MEDIA_CANONICAL_J18_RENDER_RECONCILED_NOT_CURRENTLY_PUBLISHED tenantId={} jobId={} disposition={}",
                            current.tenantId(), current.jobId(), currentReadback.disposition().name());
                }
            } else {
                Optional<RecorderRenderResult> result = jobStore.findRecorderRenderResult(
                        current.tenantId(), current.jobId());
                if (completed.status() != JobStatus.COMPLETED || result.isEmpty()
                        || !recorderResultMatchesJob(completed, result.orElseThrow())) {
                    throw new IllegalStateException("reconciled recorder result failed exact durable readback");
                }
                RecorderRenderReadback currentReadback = readRecorderRenderResult(current.jobId(), authenticated);
                if (currentReadback.disposition() != RecorderRenderReadbackDisposition.PUBLISHED
                        || currentReadback.result().isEmpty()) {
                    audit.warn("MEDIA_CANONICAL_RENDER_RECONCILED_NOT_CURRENTLY_PUBLISHED tenantId={} jobId={} disposition={}",
                            current.tenantId(), current.jobId(), currentReadback.disposition().name());
                }
            }
            reconciled = completed.status() == JobStatus.COMPLETED;
            return completed;
        } catch (java.io.IOException | RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_EVIDENCE_INCOMPLETE tenantId={} jobId={} failureType={}",
                    current.tenantId(), current.jobId(), unavailable.getClass().getSimpleName());
            return jobStore.find(current.tenantId(), current.jobId()).orElse(current);
        } finally {
            if (!reconciled && !config.productionLike()) {
                audit.warn("MEDIA_CANONICAL_RENDER_RECONCILIATION_STILL_UNKNOWN tenantId={} jobId={} stage={}",
                        current.tenantId(), current.jobId(), reconciliationStage);
            }
            deleteStagedRenderArtifact(stagedMp4);
            deleteStagedRenderArtifact(stagedCaption);
            jobStore.release(reconciliationLease);
        }
    }

    private record VerifiedRenderUploadReceipt(
            com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt receipt,
            MediaArtifact artifact) { }

    private Optional<VerifiedRenderUploadReceipt> findVerifiedRenderUploadReceipt(
            ProcessingJob job,
            ProcessingAttempt attempt,
            RenderSubmissionSnapshot snapshot,
            RequiredCompanionArtifactKind companionKind) {
        String key = companionKind == null
                ? com.ghatana.media.runtime.MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                        attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId())
                : com.ghatana.media.runtime.MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                        attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId(), companionKind);
        var receipt = artifactStore.findUploadReceipt(job.tenantId(), job.principalId(), key).orElse(null);
        if (receipt == null || !receipt.idempotencyKey().equals(key)
                || !receipt.requestFingerprint().matches("sha256:[a-f0-9]{64}")) return Optional.empty();
        var session = receipt.session();
        MediaArtifact artifact = receipt.artifact().orElse(null);
        if (session.status() != UploadStatus.COMPLETED || artifact == null
                || !session.tenantId().equals(job.tenantId())
                || !session.principalId().equals(job.principalId())
                || session.expectedSizeBytes() != artifact.sizeBytes()
                || !session.expectedSha256().equals(artifact.sha256())
                || !artifact.artifactId().equals(receipt.artifactId())
                || !artifact.tenantId().equals(job.tenantId())
                || !artifact.principalId().equals(job.principalId())
                || !artifact.expiresAt().isAfter(clock.instant())) return Optional.empty();
        MediaArtifact exact = artifactStore.artifact(job.tenantId(), MediaArtifactVersionReference.from(artifact))
                .filter(value -> value.principalId().equals(job.principalId()))
                .orElse(null);
        return exact != null && sameArtifactReadback(exact, artifact)
                ? Optional.of(new VerifiedRenderUploadReceipt(receipt, artifact)) : Optional.empty();
    }

    private Path stageRegisteredRenderArtifact(ProcessingJob job, MediaArtifact artifact, long maxBytes)
            throws java.io.IOException {
        if (artifact.sizeBytes() < 1 || artifact.sizeBytes() > maxBytes) {
            throw new IllegalArgumentException("registered render artifact exceeds its accepted output bound");
        }
        Path staged = privateStagingFile();
        boolean complete = false;
        try (OutputStream output = Files.newOutputStream(staged)) {
            ArtifactContentReadReceipt read = copyVerifiedArtifactContent(
                    job.tenantId(), job.principalId(), artifact.artifactId(), artifact.version(), output, maxBytes)
                    .orElseThrow(() -> new IllegalStateException("registered output bytes are unavailable"));
            if (!read.version().equals(artifact.version()) || read.bytesCopied() != artifact.sizeBytes()
                    || !read.sha256().equals(artifact.sha256())) {
                throw new IllegalStateException("registered output bytes do not match the exact artifact receipt");
            }
            complete = true;
            return staged;
        } finally {
            if (!complete) Files.deleteIfExists(staged);
        }
    }

    private static UploadReceiptIdentity receiptIdentity(
            com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt receipt) {
        return new UploadReceiptIdentity(
                receipt.session().uploadId(), receipt.idempotencyKey(), receipt.requestFingerprint());
    }

    private static void deleteStagedRenderArtifact(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (java.io.IOException ignored) { }
    }

    private ProcessingJob markRenderPreDispatchNoEffect(
            ProcessingJob running, ProcessingAttempt attempt, JobLease lease, String failureCode) {
        try {
            if (!jobStore.leaseValid(lease)) return jobStore.find(running.tenantId(), running.jobId()).orElse(running);
            ProcessingJob failed = new ProcessingJob(
                    running.jobId(), running.requestId(), running.tenantId(), running.principalId(), "",
                    JobType.RENDER, "", JobStatus.FAILED, running.createdAt(), running.startedAt(),
                    clock.instant(), Map.of(), failureCode, running.version() + 1, "",
                    running.requestFingerprint(), running.canonicalTargetOperationRef(),
                    running.canonicalTargetOperationVersion());
            return jobStore.markPreDispatchNoEffect(
                    running, attempt, failed, lifecycleEvent(running, failed, "INTERNAL"));
        } catch (RuntimeException unavailable) {
            audit.error("MEDIA_CANONICAL_RENDER_NO_EFFECT_WRITE_FAILED tenantId={} jobId={} failureType={}",
                    running.tenantId(), running.jobId(), unavailable.getClass().getSimpleName());
            return jobStore.find(running.tenantId(), running.jobId()).orElse(running);
        }
    }

    private static String pendingCanonicalRenderCancellationId(ProcessingJob job) {
        Map<String, Object> cancellation = canonicalCancellationRequest(job.result());
        if (cancellation == null || !"CANCEL_REQUESTED".equals(cancellation.get("state"))) return null;
        Object requestId = cancellation.get("requestId");
        return requestId instanceof String text && !text.isBlank() ? text : null;
    }

    private ProcessingJob markCanonicalRenderCancelledBeforeAttemptNoEffect(
            ProcessingJob cancellationRequested, JobLease lease, String cancellationRequestId) {
        try {
            Map<String, Object> request = canonicalCancellationRequest(cancellationRequested.result());
            if (request == null || !cancellationRequestId.equals(request.get("requestId"))) {
                return jobStore.find(cancellationRequested.tenantId(), cancellationRequested.jobId())
                        .orElse(cancellationRequested);
            }
            ProcessingJob cancelled = confirmedCancellation(cancellationRequested, "NO_EFFECT_PROVEN");
            MediaLifecycleEvent event = lifecycleEvent(
                    cancellationRequested, cancelled, "INTERNAL", cancellationRequestId);
            return jobStore.markCanonicalRenderCancelledBeforeAttemptNoEffect(
                    cancellationRequested, lease, cancelled, event);
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_PRE_ATTEMPT_CANCELLATION_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    cancellationRequested.tenantId(), cancellationRequested.jobId(),
                    unavailable.getClass().getSimpleName());
            return jobStore.find(cancellationRequested.tenantId(), cancellationRequested.jobId())
                    .orElse(cancellationRequested);
        }
    }

    private ProcessingJob markRenderCancelledNoEffect(
            ProcessingJob cancellationRequested, ProcessingAttempt attempt, JobLease lease,
            String cancellationRequestId) {
        try {
            if (!jobStore.leaseValid(lease)) {
                return jobStore.find(cancellationRequested.tenantId(), cancellationRequested.jobId())
                        .orElse(cancellationRequested);
            }
            Map<String, Object> cancellation = canonicalCancellationRequest(cancellationRequested.result());
            if (cancellation == null || !cancellationRequestId.equals(cancellation.get("requestId"))) {
                return jobStore.find(cancellationRequested.tenantId(), cancellationRequested.jobId())
                        .orElse(cancellationRequested);
            }
            ProcessingJob cancelled = confirmedCancellation(cancellationRequested, "NO_EFFECT_PROVEN");
            MediaLifecycleEvent event = lifecycleEvent(
                    cancellationRequested, cancelled, "INTERNAL", cancellationRequestId);
            return jobStore.markLocalRenderCancelledNoEffect(
                    cancellationRequested, attempt, lease, cancelled, event);
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_CANCELLATION_FINALITY_UNAVAILABLE tenantId={} jobId={} failureType={} failureReason={}",
                    cancellationRequested.tenantId(), cancellationRequested.jobId(),
                    unavailable.getClass().getSimpleName(), canonicalRenderFinalityFailureReason(unavailable));
            ProcessingJob latest = jobStore.find(cancellationRequested.tenantId(), cancellationRequested.jobId())
                    .orElse(cancellationRequested);
            try {
                if (latest.status() == JobStatus.RUNNING && jobStore.leaseValid(lease)) {
                    return markRenderOutcomeUnknown(latest, attempt, lease, unavailable);
                }
            } catch (RuntimeException fenceUnavailable) {
                unavailable.addSuppressed(fenceUnavailable);
            }
            return latest;
        }
    }

    private ProcessingJob finalizeCanonicalRenderCancellationIfRequested(
            ProcessingJob running, ProcessingAttempt attempt, JobLease lease,
            CanonicalRenderCancellation cancellation) {
        String cancellationRequestId = cancellation.cancellationRequestId();
        if (!cancellation.wasRequestedBy(cancellationRequestId)) return null;
        ProcessingJob current = jobStore.find(running.tenantId(), running.jobId()).orElse(running);
        Map<String, Object> request = canonicalCancellationRequest(current.result());
        if (request == null || !cancellationRequestId.equals(request.get("requestId"))) return null;
        if (current.status() != JobStatus.RUNNING) return current;
        return markRenderCancelledNoEffect(current, attempt, lease, cancellationRequestId);
    }

    private static String canonicalRenderFinalityFailureReason(RuntimeException failure) {
        return switch (Objects.toString(failure.getMessage(), "")) {
            case "local-render cancellation finality identity is invalid" -> "IDENTITY_MISMATCH";
            case "local-render cancellation cannot follow a typed output result" -> "OUTPUT_RESULT_PRESENT";
            case "local-render cancellation job fence changed" -> "JOB_FENCE_CHANGED";
            case "local-render cancellation lease is stale" -> "LEASE_STALE";
            case "local-render cancellation snapshot or output slot changed" -> "SNAPSHOT_CHANGED";
            case "local-render cancellation request changed" -> "REQUEST_CHANGED";
            case "local-render cancellation attempt fence changed" -> "ATTEMPT_FENCE_CHANGED";
            case "local-render cancellation has no durable dispatch marker" -> "DISPATCH_MARKER_MISSING";
            case "recorder render attempt already has an output association" -> "OUTPUT_ASSOCIATION_PRESENT";
            case "local-render cancellation cannot finalize after an exact output upload was created" -> "UPLOAD_PRESENT";
            default -> "UNAVAILABLE";
        };
    }

    private ProcessingJob markRenderOutcomeUnknown(
            ProcessingJob running, ProcessingAttempt attempt, JobLease lease, RuntimeException failure) {
        Throwable rootCause = failure;
        while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
            rootCause = rootCause.getCause();
        }
        String rootCauseMessage = rootCause.getMessage();
        if (config.productionLike()) {
            rootCauseMessage = "redacted";
        } else if (rootCauseMessage == null || rootCauseMessage.isBlank()) {
            rootCauseMessage = "unavailable";
        } else {
            rootCauseMessage = rootCauseMessage.replaceAll("[\\p{Cntrl}]", " ");
            if (rootCauseMessage.length() > 240) rootCauseMessage = rootCauseMessage.substring(0, 240);
        }
        audit.warn("MEDIA_CANONICAL_RENDER_OUTCOME_UNKNOWN tenantId={} jobId={} failureType={} rootCauseType={} rootCauseMessage={}",
                running.tenantId(), running.jobId(), failure.getClass().getSimpleName(),
                rootCause.getClass().getSimpleName(), rootCauseMessage);
        try {
            if (running.status() != JobStatus.RUNNING || !jobStore.leaseValid(lease)) return running;
            ProcessingJob unknown = new ProcessingJob(
                    running.jobId(), running.requestId(), running.tenantId(), running.principalId(), "",
                    JobType.RENDER, "", JobStatus.OUTCOME_UNKNOWN, running.createdAt(), running.startedAt(),
                    null, unknownRenderResult(running), "RENDER_OUTCOME_UNKNOWN", running.version() + 1, "",
                    running.requestFingerprint(), running.canonicalTargetOperationRef(),
                    running.canonicalTargetOperationVersion());
            return jobStore.markOutcomeUnknown( running, attempt, unknown,
                    Map.of("executionKind", "LOCAL_RENDER", "outcome", "UNKNOWN",
                            "failureType", failure.getClass().getSimpleName()),
                    unknownOutcomeEvent(unknown, "INTERNAL", running.requestId()));
        } catch (RuntimeException unavailable) {
            audit.error("MEDIA_CANONICAL_RENDER_UNKNOWN_WRITE_FAILED tenantId={} jobId={} failureType={}",
                    running.tenantId(), running.jobId(), unavailable.getClass().getSimpleName());
            return jobStore.find(running.tenantId(), running.jobId()).orElse(running);
        }
    }

    private static Map<String, Object> unknownRenderResult(ProcessingJob running) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> cancellation = canonicalCancellationRequest(running.result());
        if (cancellation != null) {
            cancellation.put("providerOutcome", "UNKNOWN");
            result.put("cancellationRequest", Map.copyOf(cancellation));
        }
        return Map.copyOf(result);
    }

    private record RenderOutputRegistrationPolicy(
            DataClassification classification, Instant expiresAt, Duration retention, Instant registeredAt) { }

    private RenderOutputRegistrationPolicy deriveRenderOutputRegistrationPolicy(
            MediaCanonicalRecorderRenderPlanResolver.DevRenderProfile profile,
            List<MediaArtifact> sourceArtifacts,
            List<SourceRightsDecisionRef> rightsReferences,
            List<RenderSourceArtifactVersionRef> exactSources,
            Instant registrationAt) {
        if (sourceArtifacts.size() != exactSources.size() || rightsReferences.size() != exactSources.size()) {
            throw new IllegalArgumentException("output registration policy must cover every exact source and rights decision");
        }
        requireCanonicalRenderOutputPolicy(profile.output());
        DataClassification classification = DataClassification.INTERNAL;
        Instant expiresAt = registrationAt.plus(Duration.ofDays(30));
        for (int index = 0; index < exactSources.size(); index++) {
            RenderSourceArtifactVersionRef exact = exactSources.get(index);
            MediaArtifact source = sourceArtifacts.get(index);
            SourceRightsDecisionRef rights = rightsReferences.get(index);
            if (!source.tenantId().equals(exact.tenantId())
                    || !source.artifactId().equals(exact.artifactId())
                    || !source.versionId().equals(exact.versionId())
                    || !rights.exactSourceArtifactVersionRef().equals(exact)) {
                throw new IllegalArgumentException("output policy inputs do not match the exact source snapshot order");
            }
            DataClassification sourceClassification = DataClassification.valueOf(source.classification());
            if (sourceClassification.ordinal() > classification.ordinal()) classification = sourceClassification;
            if (!source.expiresAt().isAfter(registrationAt) || !rights.expiresAt().isAfter(registrationAt)) {
                throw new IllegalArgumentException("source artifact or accepted rights decision expires before registration");
            }
            if (source.expiresAt().isBefore(expiresAt)) expiresAt = source.expiresAt();
            if (rights.expiresAt().isBefore(expiresAt)) expiresAt = rights.expiresAt();
        }
        expiresAt = expiresAt.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        if (!expiresAt.isAfter(registrationAt)) {
            throw new IllegalArgumentException("computed recorder output lifetime is not positive");
        }
        Duration retention = Duration.between(registrationAt, expiresAt);
        if (retention.isZero() || retention.isNegative() || retention.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("computed recorder output retention is invalid");
        }
        return new RenderOutputRegistrationPolicy(classification, expiresAt, retention, registrationAt);
    }

    private static void requireCanonicalRenderOutputPolicy(Map<String, Object> profileOutput) {
        if (!Boolean.FALSE.equals(profileOutput.get("partialSuccessAllowed"))
                || !(profileOutput.get("deliveryOptions") instanceof List<?> destinations) || !destinations.isEmpty()
                || !(profileOutput.get("artifactRegistrationPolicy") instanceof Map<?, ?> policy)
                || !(policy.get("classification") instanceof Map<?, ?> classification)
                || !(policy.get("expiresAt") instanceof Map<?, ?> expiry)
                || !"host-resolved-exact-sourceSnapshot.artifactVersionRefs-and-their-persisted-artifact-classifications"
                        .equals(classification.get("source"))
                || !"every-exact-source-version-including-caption-and-credit-sources; preserve-snapshot-order-and-repeated-occurrences"
                        .equals(classification.get("sourceRefs"))
                || !"INTERNAL".equals(classification.get("floor"))
                || !"maximum-of-INTERNAL-and-every-exact-source-artifact-classification".equals(classification.get("rule"))
                || !List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED").equals(classification.get("classOrder"))
                || !"reject".equals(classification.get("unknownOrMissing"))
                || !"never-authoritative; any-caller-value-must-equal-the-host-derived-classification-or-be-denied"
                        .equals(classification.get("callerClassification"))
                || !"host-output-registration-time".equals(expiry.get("anchor"))
                || !"minimum-of-registration-time-plus-30-days-every-exact-source-artifact-expiresAt-and-every-accepted-current-source-rights-decision-expiresAt"
                        .equals(expiry.get("rule"))
                || !"every-exact-sourceSnapshot.artifactVersionRef-including-caption-and-credit-sources"
                        .equals(expiry.get("exactSourceRefs"))
                || !"every-current-source-rights-decision-bound-to-the-exact-sourceSnapshot-version"
                        .equals(expiry.get("rightsRefs"))
                || !"expiresAt-minus-host-output-registration-time".equals(expiry.get("storageRetention"))
                || !"must-be-strictly-positive-at-registration".equals(expiry.get("remainingLifetime"))
                || !"never-authoritative; any-caller-value-must-equal-the-host-derived-bound-or-be-denied"
                        .equals(expiry.get("callerExpiryOrRetention"))
                || !"30-days; reused-existing-development-artifact-retention-cap".equals(policy.get("cap"))) {
            throw new IllegalArgumentException("resolved profile does not carry the admitted exact output registration policy");
        }
    }

    private Map<String, Object> canonicalRenderOutputMetadata(
            ProcessingJob job,
            ProcessingAttempt attempt,
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            String rendererProviderVersion,
            Map<String, Object> verification,
            String contentDigest,
            long contentSize) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("purpose", RenderPurposeBinding.fromSnapshot(snapshot).purpose());
        metadata.put("renderSchema", RECORDER_OUTPUT_SCHEMA);
        metadata.put("scope", "DEV_ONLY");
        metadata.put("renderProfileRef", snapshot.renderProfile().profileRef());
        metadata.put("engine", MediaDevCompositeRenderRuntime.ENGINE);
        metadata.put("engineVersion", rendererProviderVersion);
        metadata.put("requestId", job.requestId());
        metadata.put("requestFingerprint", job.requestFingerprint());
        metadata.put("jobId", job.jobId());
        metadata.put("attemptId", com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                job.tenantId(), job.jobId(), attempt.attemptNumber()));
        metadata.put("attemptNumber", attempt.attemptNumber());
        metadata.put("fencingToken", attempt.fencingToken());
        metadata.put("projectId", rendererRequest.projectId());
        metadata.put("revisionId", rendererRequest.revisionId());
        metadata.put("timelineId", rendererRequest.timelineId());
        metadata.put("timelineSemanticVersionId", rendererRequest.timelineSemanticVersionId());
        metadata.put("resolvedPlanVersionRef", Map.of(
                "tenantId", snapshot.resolvedPlan().tenantId(),
                "planId", snapshot.resolvedPlan().planId(),
                "fingerprint", snapshot.resolvedPlan().fingerprint()));
        metadata.put("sourceSnapshot", Map.of(
                "snapshotId", snapshot.sourceSnapshot().snapshotId(),
                "artifactVersionRefs", snapshot.sourceSnapshot().artifactVersionRefs().stream()
                        .map(RenderSourceArtifactVersionRef::toJsonValue).toList(),
                "snapshotDigest", snapshot.sourceSnapshot().snapshotDigest(),
                "projectBacked", snapshot.sourceSnapshot().projectBacked(),
                "projectRevisionRef", snapshot.sourceSnapshot().projectRevisionRef()));
        metadata.put("sourceVersionRefs", snapshot.sourceSnapshot().artifactVersionRefs().stream()
                .map(RenderSourceArtifactVersionRef::toJsonValue).toList());
        metadata.put("renderProfileVersionRef", snapshot.renderProfile().profileVersionRef());
        metadata.put("outputSlotRef", snapshot.outputSlotId());
        metadata.put("outputSlotId", snapshot.outputSlotId());
        metadata.put("outputSha256", contentDigest);
        metadata.put("outputSizeBytes", contentSize);
        metadata.put("verification", verification);
        metadata.put("sourceRightsDecisionRefs", decodeSourceRightsDecisionRefs(snapshot).stream()
                .map(MediaRuntime::sourceRightsDecisionValue).toList());
        return Map.copyOf(metadata);
    }

    private record RegisteredRenderArtifact(
            MediaArtifact artifact, UploadReceiptIdentity uploadReceiptIdentity) { }

    private RegisteredRenderArtifact registerRenderFile(
            ProcessingJob job,
            RenderSubmissionSnapshot snapshot,
            RequiredCompanionArtifactKind kind,
            Path file,
            String expectedSha256,
            long expectedSizeBytes,
            String contentType,
            String extension,
            String fileName,
            RenderOutputRegistrationPolicy policy,
            Map<String, Object> metadata,
            ProcessingAttempt attempt,
            boolean companion,
            java.util.function.BooleanSupplier currentRenderFence) {
        requireCurrentRenderFence(currentRenderFence);
        final long actualFileSize;
        try {
            actualFileSize = Files.size(file);
        } catch (java.io.IOException unavailable) {
            throw new IllegalStateException("verified render output file size could not be read", unavailable);
        }
        if (expectedSizeBytes < 1 || expectedSizeBytes > config.maximumArtifactBytes()
                || expectedSizeBytes != actualFileSize) {
            throw new IllegalArgumentException("verified render output exceeds the configured artifact ceiling");
        }
        String uploadKey = companion
                ? com.ghatana.media.runtime.MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(), attempt.attemptNumber(),
                        attempt.fencingToken(), snapshot.outputSlotId(),
                        Objects.requireNonNull(kind, "companion kind"))
                : com.ghatana.media.runtime.MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(), attempt.attemptNumber(),
                        attempt.fencingToken(), snapshot.outputSlotId());
        UploadRequest upload = new UploadRequest(
                job.tenantId(), job.principalId(), fileName, contentType, expectedSizeBytes,
                expectedSha256, policy.classification().name(), policy.retention(), metadata, policy.expiresAt());
        // Stage recorder outputs privately; only the joined final job commit publishes completion.
        String workspaceId = jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElse(null);
        UploadSession session = artifactStore.begin(upload, uploadKey, workspaceId);
        List<String> sessionMismatches = new ArrayList<>();
        if (!session.tenantId().equals(job.tenantId())) sessionMismatches.add("tenantId");
        if (!session.principalId().equals(job.principalId())) sessionMismatches.add("principalId");
        if (!session.expectedSha256().equals(expectedSha256)) sessionMismatches.add("expectedSha256");
        if (session.expectedSizeBytes() != expectedSizeBytes) sessionMismatches.add("expectedSizeBytes");
        if (!session.classification().equals(policy.classification().name())) sessionMismatches.add("classification");
        if (!session.expiresAt().equals(policy.expiresAt())) sessionMismatches.add("expiresAt");
        if (!session.fileName().equals(fileName)) sessionMismatches.add("fileName");
        if (!session.contentType().equals(contentType)) sessionMismatches.add("contentType");
        if (!sameCanonicalMetadata(session.metadata(), upload.metadata())) sessionMismatches.add("metadata");
        if (!sessionMismatches.isEmpty()) {
            throw new IllegalStateException("existing render upload session differs in "
                    + String.join(",", sessionMismatches));
        }
        if (session.status() != UploadStatus.COMPLETED) {
            streamVerifiedRenderFile(job, session, file, expectedSha256, expectedSizeBytes, currentRenderFence);
            requireCurrentRenderFence(currentRenderFence);
            artifactStore.complete(job.tenantId(), job.principalId(), session.uploadId());
        }
        requireCurrentRenderFence(currentRenderFence);
        var receipt = artifactStore.findUploadReceipt(job.tenantId(), job.principalId(), uploadKey)
                .orElseThrow(() -> new IllegalStateException("completed render upload receipt is unavailable"));
        MediaArtifact artifact = receipt.artifact().orElseThrow(
                () -> new IllegalStateException("completed render upload receipt has no artifact readback"));
        if (!receipt.idempotencyKey().equals(uploadKey)
                || !receipt.session().uploadId().equals(session.uploadId())
                || receipt.session().status() != UploadStatus.COMPLETED
                || !receipt.requestFingerprint().matches("sha256:[a-f0-9]{64}")
                || !artifact.tenantId().equals(job.tenantId())
                || !artifact.principalId().equals(job.principalId())
                || !artifact.sha256().equals(expectedSha256)
                || artifact.sizeBytes() != expectedSizeBytes
                || !artifact.classification().equals(policy.classification().name())
                || !artifact.expiresAt().equals(policy.expiresAt())
                || !sameCanonicalMetadata(artifact.metadata(), upload.metadata())) {
            throw new IllegalStateException("completed render upload receipt is not joined to the exact output artifact");
        }
        MediaArtifact exactReadback = artifactStore.artifact(
                        job.tenantId(), MediaArtifactVersionReference.from(artifact))
                .filter(value -> value.principalId().equals(job.principalId()))
                .orElseThrow(() -> new IllegalStateException("registered render artifact version is no longer current"));
        if (!sameArtifactReadback(exactReadback, artifact)) {
            throw new IllegalStateException("registered render artifact exact-version readback changed");
        }
        return new RegisteredRenderArtifact(artifact,
                new UploadReceiptIdentity(session.uploadId(), uploadKey, receipt.requestFingerprint()));
    }

    private void streamVerifiedRenderFile(
            ProcessingJob job, UploadSession session, Path file, String expectedSha256, long expectedSizeBytes,
            java.util.function.BooleanSupplier currentRenderFence) {
        try (InputStream input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[Math.max(1, config.maximumChunkBytes())];
            long total = 0;
            int index = 0;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                requireCurrentRenderFence(currentRenderFence);
                if (read == 0) continue;
                if (total > expectedSizeBytes - read) {
                    throw new IllegalArgumentException("verified render output changed size during upload");
                }
                digest.update(buffer, 0, read);
                total += read;
                byte[] chunk = java.util.Arrays.copyOf(buffer, read);
                appendChunkInternal(job.tenantId(), job.principalId(), session.uploadId(), index++, chunk);
            }
            requireCurrentRenderFence(currentRenderFence);
            String actual = java.util.HexFormat.of().formatHex(digest.digest());
            if (total != expectedSizeBytes || !actual.equals(expectedSha256)) {
                throw new IllegalArgumentException("verified render output changed digest during upload");
            }
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("verified render output could not be streamed to the artifact store", failure);
        }
    }

    private static boolean sameCanonicalMetadata(Map<?, ?> actual, Map<?, ?> expected) {
        return MediaJobRequestFingerprint.canonicalJson(actual)
                .equals(MediaJobRequestFingerprint.canonicalJson(expected));
    }

    private static boolean sameArtifactReadback(MediaArtifact actual, MediaArtifact expected) {
        return actual.tenantId().equals(expected.tenantId())
                && actual.principalId().equals(expected.principalId())
                && actual.artifactId().equals(expected.artifactId())
                && actual.versionId().equals(expected.versionId())
                && actual.fileName().equals(expected.fileName())
                && actual.contentType().equals(expected.contentType())
                && actual.sizeBytes() == expected.sizeBytes()
                && actual.sha256().equals(expected.sha256())
                && actual.objectReference().equals(expected.objectReference())
                && actual.classification().equals(expected.classification())
                && actual.createdAt().equals(expected.createdAt())
                && actual.expiresAt().equals(expected.expiresAt())
                && sameCanonicalMetadata(actual.metadata(), expected.metadata());
    }

    private static void requireCurrentRenderFence(java.util.function.BooleanSupplier currentRenderFence) {
        if (currentRenderFence == null || !currentRenderFence.getAsBoolean()) {
            throw new IllegalStateException("recorder render lease or maximum-duration fence is no longer current");
        }
    }

    private static String safeArtifactName(String value) {
        String safe = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() <= 96 ? safe : safe.substring(0, 96);
    }

    private Map<String, Object> canonicalRenderRejection(
            MediaCanonicalJobSubmitRequest request, String requestFingerprint, String code, String message) {
        return Map.of(
                "outcome", "REJECTED",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", requestFingerprint,
                "observedAt", clock.instant().toString(),
                "error", Map.of(
                        "code", code,
                        "message", message));
    }

    /** Submit a render only after its admission permit and durable snapshot have been secured. */
    private <T> CompletableFuture<T> executeRecorderRender(
            MediaDevRenderAdmission.Permit permit, java.util.function.Supplier<T> work) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(work, "work");
        RecorderWorkerFuture<T> completion = new RecorderWorkerFuture<>(permit);
        FutureTask<Void> task = new FutureTask<>(() -> {
            if (completion.isCancelled()) {
                permit.close();
                return null;
            }
            try {
                completion.complete(permit.run(work));
            } catch (RuntimeException | Error failure) {
                completion.completeExceptionally(failure);
                throw failure;
            }
            return null;
        });
        completion.attach(task);
        try {
            recorderRenderExecutor.execute(task);
        } catch (RejectedExecutionException failure) {
            permit.close();
            completion.completeExceptionally(failure);
        }
        return completion;
    }

    static String canonicalRenderSubmissionFingerprint(
            Map<String, Object> canonicalRequest,
            Map<String, Object> directRequestFields,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return canonicalRenderSubmissionFingerprint(
                canonicalRequest, directRequestFields, authenticated, List.of());
    }

    /** Effect confirmation's immutable input digest excludes explicitConfirmation to avoid a digest cycle. */
    static String canonicalRenderImmutableInputFingerprint(
            Map<String, Object> canonicalRequest,
            Map<String, Object> directRequestFields,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            List<Map<String, Object>> requiredCompanionArtifacts) {
        return canonicalRenderFingerprint(canonicalRequest, directRequestFields, authenticated,
                requiredCompanionArtifacts, false, true);
    }

    static String canonicalRenderSubmissionFingerprint(
            Map<String, Object> canonicalRequest,
            Map<String, Object> directRequestFields,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            List<Map<String, Object>> requiredCompanionArtifacts) {
        // The durable idempotency fingerprint is over the exact validated transport payload, including the
        // caller's explicit confirmation. Host-derived companion requirements belong to the immutable effect
        // digest below and are not caller fields in job.submit.v1.
        return canonicalRenderFingerprint(canonicalRequest, directRequestFields, authenticated,
                List.of(), true, false);
    }

    private static String canonicalRenderFingerprint(
            Map<String, Object> canonicalRequest,
            Map<String, Object> directRequestFields,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            List<Map<String, Object>> requiredCompanionArtifacts,
            boolean includeExplicitConfirmation,
            boolean includeHostDerivedCompanionRequirements) {
        Objects.requireNonNull(requiredCompanionArtifacts, "requiredCompanionArtifacts");
        Object rawSnapshot = directRequestFields.get("sourceSnapshot");
        if (!(rawSnapshot instanceof Map<?, ?> snapshot)
                || !(snapshot.get("artifactVersionRefs") instanceof List<?> sourceRefs)
                || !(snapshot.get("projectBacked") instanceof Boolean projectBacked)) {
            throw new IllegalArgumentException("Canonical source snapshot is invalid");
        }
        Map<String, Object> canonicalSnapshot = new LinkedHashMap<>();
        canonicalSnapshot.put("snapshotId", snapshot.get("snapshotId"));
        canonicalSnapshot.put("artifactVersionRefs", sourceRefs);
        canonicalSnapshot.put("projectBacked", projectBacked);
        if (projectBacked) canonicalSnapshot.put("projectRevisionRef", snapshot.get("projectRevisionRef"));
        String recomputedSnapshotDigest = "sha256:" + sha256Hex(
                MediaJobRequestFingerprint.canonicalJson(canonicalSnapshot));
        if (!recomputedSnapshotDigest.equals(snapshot.get("snapshotDigest"))) {
            throw new IllegalArgumentException(
                    "Canonical source snapshot digest does not match its ordered source versions");
        }

        Map<String, Object> fingerprintMaterial = new LinkedHashMap<>();
        fingerprintMaterial.put("schema", "media.operation.job.submit.v1#media.operation.action.submit-render");
        fingerprintMaterial.put("operationRef", canonicalRequest.get("operationRef"));
        fingerprintMaterial.put("operationVersion", canonicalRequest.get("operationVersion"));
        fingerprintMaterial.put("capabilityRef", canonicalRequest.get("capabilityRef"));
        fingerprintMaterial.put("targetOperationRef", canonicalRequest.get("targetOperationRef"));
        fingerprintMaterial.put("targetOperationVersion", canonicalRequest.get("targetOperationVersion"));
        fingerprintMaterial.put("requestId", canonicalRequest.get("requestId"));
        fingerprintMaterial.put("tenantId", authenticated.tenantId());
        fingerprintMaterial.put("principalId", authenticated.principalId());
        fingerprintMaterial.put("typedInputs", canonicalRequest.get("typedInputs"));
        fingerprintMaterial.put("parameters", canonicalRequest.get("parameters"));
        fingerprintMaterial.put("profile", canonicalRequest.get("profile"));
        fingerprintMaterial.put("fallbackPolicy", canonicalRequest.get("fallbackPolicy"));
        fingerprintMaterial.put("deadline", canonicalRequest.get("deadline"));
        fingerprintMaterial.put("resourceBudget", canonicalRequest.get("resourceBudget"));
        fingerprintMaterial.put("purpose", canonicalRequest.get("purpose"));
        fingerprintMaterial.put("purposeRef", canonicalRequest.get("purposeRef"));
        Map<String, Object> immutableDirectInputs = new LinkedHashMap<>(directRequestFields);
        if (!includeExplicitConfirmation) immutableDirectInputs.remove("explicitConfirmation");
        if (includeHostDerivedCompanionRequirements) {
            fingerprintMaterial.put("requiredCompanionArtifacts", List.copyOf(requiredCompanionArtifacts));
        }
        fingerprintMaterial.put("directRequestFields", immutableDirectInputs);
        return "sha256:" + sha256Hex(MediaJobRequestFingerprint.canonicalJson(fingerprintMaterial));
    }

    /**
     * Recomputes the host-observed submit-render effect digest from trusted identity and the
     * exact owner-resolved plan. The request's effectDigest is only compared with this value;
     * it never establishes confirmation or actor authority.
     */
    static String canonicalRenderEffectDigest(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String requestId,
            RenderPlanVersionRef resolvedPlan,
            String immutableInputFingerprint) {
        Objects.requireNonNull(authenticated, "authenticated");
        Objects.requireNonNull(resolvedPlan, "resolvedPlan");
        if (!authenticated.tenantId().equals(resolvedPlan.tenantId())) {
            throw new SecurityException("resolved plan tenant does not match the authenticated principal");
        }
        if (requestId == null || requestId.isBlank() || requestId.length() > 128
                || immutableInputFingerprint == null
                || !immutableInputFingerprint.matches("sha256:[a-f0-9]{64}")) {
            throw new IllegalArgumentException("canonical confirmation request and immutable input fingerprint are required");
        }
        Map<String, Object> planIdentity = Map.of(
                "tenantId", resolvedPlan.tenantId(), "planId", resolvedPlan.planId());
        Map<String, Object> planVersion = Map.of(
                "planId", resolvedPlan.planId(), "fingerprint", resolvedPlan.fingerprint());
        List<Object> material = List.of(
                authenticated.tenantId(), authenticated.principalId(), requestId,
                "media.operation.action.submit-render", 1,
                planIdentity, planVersion, immutableInputFingerprint);
        return "sha256:" + sha256Hex(MediaJobRequestFingerprint.canonicalJson(material));
    }

    /**
     * Builds the immutable host receipt for the authenticated submit-render intent after the plan owner has
     * resolved its exact identity and version. Caller confirmation is intent only: its actor/time are ignored,
     * and its target/digest must agree with this exact effect.
     */
    static Map<String, Object> canonicalRenderConfirmationReceipt(
            Map<String, Object> callerConfirmation,
            AuthenticatedPrincipal authenticated,
            String requestId,
            RenderPlanVersionRef resolvedPlan,
            String immutableInputFingerprint,
            Instant observedAt) {
        Objects.requireNonNull(callerConfirmation, "callerConfirmation");
        Objects.requireNonNull(observedAt, "observedAt");
        if (!Boolean.TRUE.equals(callerConfirmation.get("confirmed"))) {
            throw new SecurityException("submit-render intent must explicitly confirm the resolved effect");
        }
        Map<String, Object> planIdentity = Map.of(
                "tenantId", resolvedPlan.tenantId(), "planId", resolvedPlan.planId());
        Map<String, Object> expectedTarget = Map.of(
                "objectType", "media.domain.resolved-plan", "identity", planIdentity);
        if (!expectedTarget.equals(callerConfirmation.get("targetRef"))) {
            throw new SecurityException("submit-render confirmation target does not match the owner-resolved plan");
        }
        String effectDigest = canonicalRenderEffectDigest(
                authenticated, requestId, resolvedPlan, immutableInputFingerprint);
        if (!effectDigest.equals(callerConfirmation.get("effectDigest"))) {
            throw new SecurityException("submit-render confirmation digest does not match the resolved effect");
        }

        Map<String, Object> planVersion = Map.of(
                "planId", resolvedPlan.planId(), "fingerprint", resolvedPlan.fingerprint());
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schemaId", "media.operation.action.submit-render.confirmation-receipt.v1");
        receipt.put("actorPrincipalId", authenticated.principalId());
        receipt.put("requestId", requestId);
        receipt.put("operationRef", "media.operation.action.submit-render");
        receipt.put("operationVersion", 1);
        receipt.put("planIdentity", planIdentity);
        receipt.put("planVersion", planVersion);
        receipt.put("immutableInputFingerprint", immutableInputFingerprint);
        receipt.put("effectDigest", effectDigest);
        receipt.put("observedAt", observedAt.toString());
        return java.util.Collections.unmodifiableMap(receipt);
    }

    /**
     * Prepares the legacy fixed-DAG local H-02 prototype through MediaRuntime.
     * This compatibility path lacks exact source/schema/compiler input refs and
     * does not create a job, mutate a project, or authorize provider dispatch.
     */
    public MediaProductionSpecCompiler.CompiledPlan compileProductionSpec(
            MediaProductionSpecCompiler.ProductionSpec spec,
            String optionalProjectRevisionRef,
            com.ghatana.media.runtime.MediaProductionAdmissionBinding.Binding admissionContext) {
        ensureOpen();
        return new MediaProductionSpecCompiler().compile(spec, optionalProjectRevisionRef, admissionContext);
    }

    /**
     * Prepares a candidate bound to the required PDP-1 schema and compiler
     * contract inputs. Like the compatibility overload, this remains local and
     * effect-free; it does not create a job or admit provider execution.
     */
    public MediaProductionSpecCompiler.CompiledPlan compileProductionSpec(
            MediaProductionSpecCompiler.ProductionSpec spec,
            MediaProductionSpecCompiler.CompilationInputs compilationInputs,
            String optionalProjectRevisionRef,
            com.ghatana.media.runtime.MediaProductionAdmissionBinding.Binding admissionContext) {
        ensureOpen();
        return new MediaProductionSpecCompiler().compileWithInputs(
                spec, compilationInputs, optionalProjectRevisionRef, admissionContext);
    }

    /**
     * Resolves the exact versioned spec, schema, and compiler-contract bytes
     * through the supplied resolver before preparing the local candidate.
     * The resolver remains responsible for authenticated immutable-version
     * lookup. This method validates and fingerprints content but neither
     * interprets compiler step semantics nor admits runtime effects.
     */
    public MediaProductionSpecCompiler.CompiledPlan compileProductionSpec(
            MediaProductionSpecCompiler.ProductionSpec spec,
            MediaProductionSpecCompiler.CompilationInputs compilationInputs,
            String optionalProjectRevisionRef,
            com.ghatana.media.runtime.MediaProductionAdmissionBinding.Binding admissionContext,
            com.ghatana.media.runtime.MediaVersionedContractContent.Resolver contentResolver) {
        ensureOpen();
        return new MediaProductionSpecCompiler().compileWithResolvedContentFingerprints(
                spec, compilationInputs, optionalProjectRevisionRef, admissionContext, contentResolver);
    }

    /** Returns the fail-closed disposition for optional target-schema migration inputs. */
    public MediaProductionSpecCompiler.SchemaMigrationAssessment assessProductionSchemaMigration(
            MediaProductionSpecCompiler.CompilationInputs sourceInputs,
            MediaProductionSpecCompiler.SchemaMigrationRequest request) {
        ensureOpen();
        return new MediaProductionSpecCompiler().assessSchemaMigration(sourceInputs, request);
    }

    /**
     * Submits a job bound to the principal established at the authenticated ingress boundary.
     * The request's tenant/principal must match the credential exactly; request identity
     * fields are lookup inputs and never authority on their own.
     */
    @Override
    public ProcessingJob submit(
            ProcessingJobRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return submit(request, authenticated, null, null);
    }

    ProcessingJob submit(
            ProcessingJobRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId) {
        return submit(request, authenticated, workspaceId, null);
    }

    @Override
    public ProcessingJob submit(
            ProcessingJobRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId,
            String userBearerToken) {
        return submit(request, authenticated, workspaceId, userBearerToken, null);
    }

    private ProcessingJob submit(ProcessingJobRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId, String userBearerToken, MediaArtifactVersionReference exactChildSource) {
        return submit(request, authenticated, workspaceId, userBearerToken, exactChildSource, "");
    }

    private ProcessingJob submit(ProcessingJobRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId, String userBearerToken, MediaArtifactVersionReference exactChildSource,
            String requiredProviderVersion) {
        ensureOpen();
        if (workloadDelegation != null && (workspaceId == null || workspaceId.isBlank()
                || userBearerToken == null || userBearerToken.isBlank())) {
            throw new WorkloadDelegationUnavailableException();
        }
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException(
                    "Media job request does not match the authenticated principal");
        }
        rejectGenericRenderSubmission(request);
        rejectUnadmittedMultimodalTypedResult(request);
        if (request.jobType() == JobType.TRANSCODE
                && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(request.canonicalTargetOperationRef())) {
            throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "TRANSCODE", "canonical typed transcode must use the profile-authorized reservation path");
        }
        if (request.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.VISION
                && request.canonicalTargetOperationRef() != null) {
            // VISION target-operation bindings are not admitted until the exact canonical
            // request and typed result are validated by a VISION operation adapter. The
            // current provider accepts only the legacy family request and must not run under
            // a caller-supplied operation identity that it does not interpret.
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "canonical VISION operation binding is not admitted without typed request and result validation");
        }
        if (MediaRightsConsentComposition.referencesVoiceOrLikeness(request.parameters())) {
            // A statement on the job's primary source cannot authorize a separately referenced voice or
            // likeness artifact. The canonical job contract does not yet resolve and revalidate those exact
            // artifact versions, and the installed local speech profile does not support cloning. Refuse before
            // reading the source, selecting a provider, creating a durable job, or dispatching any effect.
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "voice or likeness artifact references are not admitted by canonical job processing");
        }
        ArtifactVersion requestedVersion = request.requestedArtifactVersion().orElse(null);
        MediaArtifactVersionReference exactSource = exactChildSource;
        if ("media.operation.capability.media-multimodal-analyze-cross-modal".equals(
                request.canonicalTargetOperationRef())) {
            var spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(request);
            String versionId = spec.boundSourceVersionId().orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "SOURCE_ARTIFACT"));
            exactSource = new MediaArtifactVersionReference(request.artifactId(), versionId);
        }
        if (exactSource != null && !request.artifactId().equals(exactSource.artifactId())) {
            throw new SecurityException("Exact source does not match the requested artifact");
        }
        MediaArtifact artifact = exactSource != null
                ? artifactStore.artifact(request.tenantId(), exactSource).filter(this::recorderOutputPublished)
                        .filter(value -> requestedVersion != null && requestedVersion.equals(value.version()))
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "SOURCE_ARTIFACT"))
                : requestedVersion == null
                ? artifactStore.artifact(request.tenantId(), request.artifactId())
                        .filter(this::recorderOutputPublished)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Media artifact not found: " + request.artifactId()))
                : artifactStore.artifact(request.tenantId(), request.artifactId(), requestedVersion)
                        .filter(this::recorderOutputPublished)
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "SOURCE_ARTIFACT"));
        if (!artifact.principalId().equals(request.principalId())) {
            throw new SecurityException("Media artifact is not owned by the authenticated principal");
        }
        requireProductionSourceRightsAuthority(request.jobType());
        List<MediaProcessingProvider> providers = requireChildProviderVersion(
                selectProcessingProviders(request), requiredProviderVersion, request.jobType());
        MediaProcessingProvider provider = providers.getFirst();
        if (request.jobType() == JobType.MULTIMODAL) {
            requireParentProviderVersion(
                    com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(request), provider);
        }
        if (request.jobType() == JobType.MULTIMODAL
                && (!(provider instanceof com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider multimodal)
                    || !multimodal.admits(request, artifact, authenticated, clock.instant()))) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "current PXD-239 profile and method qualification is unavailable");
        }
        // Opt-in provider contract check: refuse invalid parameters before any job, attempt or effect exists.
        provider.validateSubmission(request);
        MediaSourceAuthorizationContracts.Evidence sourceAuthorization = null;
        if (request.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT) {
            sourceAuthorization = admitSpeechToTextOrThrow(request, artifact, provider, authenticated);
            // The authorization evidence is bound to the exact provider/profile. STT must not
            // silently fall back to a provider with a different model or processing boundary.
            providers = List.of(provider);
        } else if (WAVE2_SOURCE_RIGHTS_JOB_TYPES.contains(request.jobType())) {
            // Multimodal is always governed. Vision's local diagnostic development path remains
            // available without an authority, while production and every external provider need
            // exact versioned owner rights and current policy before job creation.
            boolean rightsRequired = request.jobType()
                            == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL
                    || config.productionLike() || sourceAuthorizationAuthority != null
                    || provider.processingBoundary() == ProcessingBoundary.EXTERNAL;
            if (rightsRequired) {
                sourceAuthorization = admitWave2SourceOperationOrThrow(
                        request, artifact, provider, authenticated);
                providers = List.of(provider);
            }
        } else if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
            sourceAuthorization = admitWave2SourceOperationOrThrow(
                    request, artifact, provider, authenticated);
            providers = List.of(provider);
        }
        requireSourceRightsAdmission(request.jobType(), sourceAuthorization, provider);
        if (MediaSemanticRedactionRuntime.promotionRequested(request) && !semanticRedaction.available()) {
            throw new IllegalStateException(
                    "DEIDENTIFIED promotion requires a ready Media semantic redaction provider");
        }
        List<ProviderDescriptor> providerDescriptors = providers.stream()
                .map(candidate -> new ProviderDescriptor(candidate.providerId(), candidate.providerVersion(),
                        candidate.modelVersion(request.jobType())))
                .toList();
        String requestFingerprint = MediaJobRequestFingerprint.compute(request, providerDescriptors);
        String jobId = UUID.randomUUID().toString();
        ProcessingJob candidate = new ProcessingJob(
                jobId, request.requestId(), request.tenantId(), request.principalId(), request.artifactId(),
                request.jobType(), provider.providerId(), JobStatus.ACCEPTED,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), null, null,
                Map.of(), "", 1, artifact.version().value(), requestFingerprint,
                request.canonicalTargetOperationRef(), request.canonicalTargetOperationVersion());
        String submissionDigest = MediaSubmissionDigest.compute(request, artifact.version().value(), providers);
        var sttSnapshot = com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot.from(
                request, sourceAuthorization);
        var multimodalSnapshot = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot.from(
                request, sourceAuthorization);
        ProcessingJob accepted;
        io.micrometer.core.instrument.Timer.Sample jobSample = workflowMetrics.startTimer();
        try {
            if (jobStore.supportsAtomicAcceptedLifecycleEvent()) {
                MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                        "media:media.job.accepted:" + candidate.jobId() + ":" + candidate.version(),
                        "media.job.accepted", candidate.tenantId(), candidate.principalId(),
                        request.correlationId(), candidate.requestId(), "processing-job", candidate.jobId(),
                        candidate.version(), acceptedEventClassification(artifact.classification()),
                        candidate.createdAt(), Map.of(
                                "jobId", candidate.jobId(),
                                "operationRef", "media.operation-slice.submit-job",
                                "admissionState", "ACCEPTED"));
                accepted = jobStore.create(candidate, submissionDigest, sttSnapshot,
                        multimodalSnapshot, acceptedEvent, workspaceId);
            } else {
                accepted = jobStore.create(
                        candidate, submissionDigest, sttSnapshot, multimodalSnapshot, null, workspaceId);
            }
        } finally {
            workflowMetrics.stopTimer(jobSample, MediaWorkflowMetrics.Stage.JOB);
        }
        boolean replay = !accepted.jobId().equals(jobId);
        if (replay) {
            audit.info("MEDIA_JOB_IDEMPOTENT_REPLAY tenantId={} requestId={} jobId={} status={}",
                    request.tenantId(), request.requestId(), accepted.jobId(), accepted.status());
        }
        if (accepted.status() == JobStatus.ACCEPTED && workloadDelegation != null) {
            launchDelegatedAcceptedJob(accepted, request, providers, sourceAuthorization, authenticated,
                    workspaceId, userBearerToken);
        } else if (!replay && accepted.status() == JobStatus.ACCEPTED) {
            Cancellation cancellation = new Cancellation();
            CompletableFuture<?> future = startJob(
                    accepted, request, providers, cancellation, sourceAuthorization, authenticated);
            JobControl control = new JobControl(cancellation, future);
            activeJobs.put(jobId, control);
            future.whenComplete((result, failure) -> activeJobs.remove(jobId, control));
            // A local provider may complete synchronously before the control is registered. Do not
            // leave such an already-terminal job in the active set.
            if (future.isDone()) activeJobs.remove(jobId, control);
            audit.info("MEDIA_JOB_ACCEPTED tenantId={} requestId={} jobId={} artifactId={} type={} provider={} consentAuthority={} semanticPromotionRequested={}",
                    request.tenantId(), request.requestId(), jobId, request.artifactId(), request.jobType(),
                    provider.providerId(), "verified-at-dispatch", MediaSemanticRedactionRuntime.promotionRequested(request));
        }
        if (replay && accepted.status() == JobStatus.COMPLETED && workloadDelegation != null) {
            ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            requireWorkloadDelegationForDisclosure(latest);
        }
        return accepted;
    }

    /**
     * Keeps every mapped PDP-1 v1 MULTIMODAL result operation closed before source reads,
     * provider selection, job creation or attempts. PXD-239 claims can only be emitted after
     * current profile/method resolution; that owner authority is not composed in Media yet.
     */
    private static void rejectUnadmittedMultimodalTypedResult(ProcessingJobRequest request) {
        if (request.jobType() != JobType.MULTIMODAL) return;

        final com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec;
        try {
            spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(request);
        } catch (RuntimeException malformed) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "multimodal operation spec is missing or malformed");
        }
        if (spec == null) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "multimodal operation spec is missing or malformed");
        }
        if (!spec.operationRef().equals(request.canonicalTargetOperationRef())
                || !Long.valueOf(spec.operationVersion()).equals(request.canonicalTargetOperationVersion())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "canonical target operation binding is missing or differs from the validated multimodal operation");
        }
        // Only cross-modal has a typed publisher and an opt-in qualification authority.
        // All other mapped operations remain closed until their own contracts are composed.
        if (!"media.operation.capability.media-multimodal-analyze-cross-modal".equals(spec.operationRef())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "PXD-239 profile and method resolution is unavailable for this operation");
        }
    }

    private void launchDelegatedAcceptedJob(
            ProcessingJob accepted,
            ProcessingJobRequest request,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String requestedWorkspaceId,
            String userBearerToken) {
        Object lock = workloadAdmissionLocks.computeIfAbsent(accepted.jobId(), ignored -> new Object());
        try {
            synchronized (lock) {
                ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
                if (latest.status() != JobStatus.ACCEPTED || activeJobs.containsKey(latest.jobId())) return;
                var expected = ensureWorkloadDelegation(latest, requestedWorkspaceId, userBearerToken);
                try {
                    requireCurrentWorkloadDelegation(latest, 1, expected);
                } catch (WorkloadDelegationDeniedException denied) {
                    // The durable job and delegation reference already exist, but provider handoff
                    // has not started. Record the definitive Shared denial as a no-effect failure.
                    markWorkloadDelegationNoEffect(latest, "WORKLOAD_DELEGATION_DENIED");
                    throw denied;
                }
                Cancellation cancellation = new Cancellation();
                CompletableFuture<?> future = startJob(
                        latest, request, providers, cancellation, sourceAuthorization, authenticated);
                JobControl control = new JobControl(cancellation, future);
                activeJobs.put(latest.jobId(), control);
                future.whenComplete((ignored, failure) -> activeJobs.remove(latest.jobId(), control));
                if (future.isDone()) activeJobs.remove(latest.jobId(), control);
                audit.info("MEDIA_JOB_ACCEPTED tenantId={} requestId={} jobId={} artifactId={} type={} provider={} workloadDelegationRequired=true",
                        request.tenantId(), request.requestId(), latest.jobId(), request.artifactId(),
                        request.jobType(), providers.getFirst().providerId());
            }
        } finally {
            if (!activeJobs.containsKey(accepted.jobId())) workloadAdmissionLocks.remove(accepted.jobId(), lock);
        }
    }

    private MediaJobStore.WorkloadDelegationBinding ensureWorkloadDelegation(
            ProcessingJob job, String requestedWorkspaceId, String userBearerToken) {
        return ensureWorkloadDelegation(job, requestedWorkspaceId, userBearerToken,
                () -> jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElse(null));
    }

    private MediaJobStore.WorkloadDelegationBinding ensureWorkloadDelegation(
            ProcessingJob job, String requestedWorkspaceId, String userBearerToken,
            java.util.function.Supplier<String> workspaceSource) {
        if (workloadDelegation == null) return null;
        if (userBearerToken == null || userBearerToken.isBlank()) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_USER_BEARER_REQUIRED");
            throw new SecurityException("A verified OIDC user bearer is required to delegate Media job work");
        }
        if (!jobStore.durable() || !jobStore.supportsWorkloadDelegationReferences()) {
            throw new WorkloadDelegationUnavailableException();
        }
        String workspaceId = workspaceSource.get();
        if (workspaceId == null || workspaceId.isBlank()) throw new WorkloadDelegationUnavailableException();
        if (requestedWorkspaceId != null && !requestedWorkspaceId.equals(workspaceId)) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_WORKSPACE_BINDING_CONFLICT");
            throw new WorkloadDelegationConflictException();
        }
        Instant expiresAt = job.createdAt().plus(MAX_WORKLOAD_DELEGATION_LIFETIME);
        WorkloadDelegationOperation operation = workloadDelegationOperation(job);
        WorkloadDelegationGateway.CreateRequest create = new WorkloadDelegationGateway.CreateRequest(
                job.tenantId(), job.principalId(), workspaceId,
                operation.operationRef(), operation.operationVersion(),
                operation.operationScope(), job.jobId(), 1, expiresAt);
        Optional<WorkloadDelegationGateway.Outcome> result = measureTranscodeDelegation(job,
                MediaTranscodeAdmissionMetrics.Stage.DELEGATION_CREATE,
                () -> workloadDelegation.create(create, userBearerToken));
        if (result.isEmpty()) throw new WorkloadDelegationUnavailableException();
        WorkloadDelegationGateway.Outcome outcome = result.orElseThrow();
        if (outcome.decision() == WorkloadDelegationGateway.Decision.DENIED) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_DELEGATION_DENIED");
            throw new WorkloadDelegationDeniedException();
        }
        if (outcome.decision() != WorkloadDelegationGateway.Decision.ALLOWED) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_DELEGATION_" + outcome.decision().name());
            throw new WorkloadDelegationConflictException();
        }
        var binding = measureTranscodeDelegation(job, MediaTranscodeAdmissionMetrics.Stage.DELEGATION_PERSIST,
                () -> jobStore.persistWorkloadDelegationBinding(job.tenantId(), job.jobId(), 1, outcome.delegationRef()));
        var expected = new MediaJobStore.WorkloadDelegationBinding(outcome.delegationRef(), workspaceId);
        if (binding == null || binding.filter(expected::equals).isEmpty()) {
            throw new WorkloadDelegationUnavailableException();
        }
        // The store verified the immutable workspace and reference in the committing transaction.
        return binding.orElseThrow();
    }

    private Map<String, Object> prepareCanonicalWorkloadDelegation(
            ProcessingJob job,
            String workspaceId,
            String userBearerToken,
            MediaCanonicalJobSubmitRequest request,
            String transportFingerprint) {
        if (workloadDelegation == null) return null;
        try {
            ensureCurrentWorkloadDelegation(job, workspaceId, userBearerToken);
            return null;
        } catch (WorkloadDelegationDeniedException denied) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_DELEGATION_DENIED");
            return canonicalRenderRejection(request, transportFingerprint, "WORKLOAD_DELEGATION_DENIED",
                    "current workspace membership denied this canonical render attempt");
        } catch (WorkloadDelegationConflictException conflict) {
            markWorkloadDelegationNoEffect(job, "WORKLOAD_DELEGATION_CONFLICT");
            return canonicalRenderRejection(request, transportFingerprint, "WORKLOAD_DELEGATION_CONFLICT",
                    "canonical render delegation binding conflicts with the accepted attempt");
        } catch (RuntimeException unavailable) {
            return canonicalRenderUnknown(request, transportFingerprint,
                    "current Shared workload authority could not be verified before dispatch");
        }
    }

    void ensureCurrentWorkloadDelegation(ProcessingJob job, String workspaceId, String userBearerToken) {
        var expected = ensureWorkloadDelegation(job, workspaceId, userBearerToken);
        requireCurrentWorkloadDelegation(job, 1, expected);
    }

    private WorkloadDelegationGateway.Outcome requireCurrentWorkloadDelegation(ProcessingJob job, int attempt) {
        return requireCurrentWorkloadDelegation(job, attempt, null);
    }

    private WorkloadDelegationGateway.Outcome requireCurrentWorkloadDelegation(
            ProcessingJob job, int attempt, MediaJobStore.WorkloadDelegationBinding expected) {
        if (workloadDelegation == null) return null;
        if (attempt < 1 || !jobStore.supportsWorkloadDelegationReferences()) {
            throw new WorkloadDelegationUnavailableException();
        }
        // A supplied binding comes only from the store's verified persistence operation.
        // Later effect/disclosure checks still reread the binding and resolve current Shared authority.
        var binding = expected == null ? jobStore.workloadDelegationBinding(job.tenantId(), job.jobId(), attempt)
                : Optional.of(expected);
        var verifiedBinding = binding
                .orElseThrow(WorkloadDelegationUnavailableException::new);
        if (expected != null && !expected.equals(verifiedBinding)) {
            throw new WorkloadDelegationUnavailableException();
        }
        String ref = verifiedBinding.delegationRef();
        String workspaceId = verifiedBinding.workspaceId();
        WorkloadDelegationOperation operation = workloadDelegationOperation(job);
        WorkloadDelegationGateway.ResolveRequest request = new WorkloadDelegationGateway.ResolveRequest(
                job.tenantId(), job.principalId(), workspaceId,
                ref, job.jobId(), attempt, operation.operationRef(),
                operation.operationVersion(), operation.operationScope());
        Optional<WorkloadDelegationGateway.Outcome> result = expected == null ? workloadDelegation.resolve(request)
                : measureTranscodeDelegation(job, MediaTranscodeAdmissionMetrics.Stage.DELEGATION_RESOLVE,
                        () -> workloadDelegation.resolve(request));
        if (result.isEmpty()) throw new WorkloadDelegationUnavailableException();
        WorkloadDelegationGateway.Outcome outcome = result.orElseThrow();
        if (outcome.decision() == WorkloadDelegationGateway.Decision.DENIED) {
            throw new WorkloadDelegationDeniedException();
        }
        if (outcome.decision() != WorkloadDelegationGateway.Decision.ALLOWED) {
            throw new WorkloadDelegationConflictException();
        }
        return outcome;
    }

    private <T> T measureTranscodeDelegation(ProcessingJob job, MediaTranscodeAdmissionMetrics.Stage stage,
                                              java.util.function.Supplier<T> operation) {
        return job.jobType() == JobType.TRANSCODE ? transcodeAdmissionMetrics.measure(stage, operation) : operation.get();
    }

    private record WorkloadDelegationOperation(String operationRef, int operationVersion, String operationScope) { }

    private static WorkloadDelegationOperation workloadDelegationOperation(ProcessingJob job) {
        if (job.jobType() == JobType.RENDER) {
            if (!RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(job.canonicalTargetOperationVersion())) {
                throw new WorkloadDelegationUnavailableException();
            }
            return new WorkloadDelegationOperation(RenderSubmissionSnapshot.OPERATION_REF, 1,
                    MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
        }
        if (job.jobType() == JobType.TRANSCODE) {
            if (!MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                            .equals(job.canonicalTargetOperationVersion())) {
                throw new WorkloadDelegationUnavailableException();
            }
            return new WorkloadDelegationOperation(job.canonicalTargetOperationRef(),
                    Math.toIntExact(job.canonicalTargetOperationVersion()),
                    MediaSharedWorkspaceMembership.CANONICAL_JOB_SUBMIT_SCOPE);
        }
        if (job.canonicalTargetOperationRef() != null) {
            if (!Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())) {
                throw new WorkloadDelegationUnavailableException();
            }
            String operationScope = switch (job.jobType()) {
                case VISION -> {
                    if (!WORKLOAD_VISION_V1_TARGET_OPERATION_REFS.contains(job.canonicalTargetOperationRef())) {
                        throw new WorkloadDelegationUnavailableException();
                    }
                    yield MediaSharedWorkspaceMembership.VISION_ANALYSIS_SCOPE;
                }
                case MULTIMODAL -> {
                    if (!WORKLOAD_MULTIMODAL_V1_TARGET_OPERATION_REFS.contains(
                            job.canonicalTargetOperationRef())) {
                        throw new WorkloadDelegationUnavailableException();
                    }
                    yield MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE;
                }
                default -> throw new WorkloadDelegationUnavailableException();
            };
            return new WorkloadDelegationOperation(job.canonicalTargetOperationRef(),
                    Math.toIntExact(job.canonicalTargetOperationVersion()), operationScope);
        }
        return new WorkloadDelegationOperation(WORKLOAD_SUBMIT_OPERATION_REF,
                WORKLOAD_SUBMIT_OPERATION_VERSION, WORKLOAD_SUBMIT_OPERATION_SCOPE);
    }

    private void requireWorkloadDelegationForDisclosure(ProcessingJob job) {
        if (workloadDelegation != null && job.status() == JobStatus.COMPLETED) {
            requireCurrentWorkloadDelegation(job, 1);
        }
    }

    private boolean workloadDelegationCurrent(ProcessingJob job, ProcessingAttempt attempt) {
        if (workloadDelegation == null) return true;
        if (attempt == null) return false;
        try {
            requireCurrentWorkloadDelegation(job, attempt.attemptNumber());
            return true;
        } catch (RuntimeException unavailableOrDenied) {
            return false;
        }
    }

    private void requireCurrentWorkloadDelegationBeforeArtifactEffect(
            ProcessingJob job, ProcessingAttempt attempt) {
        if (workloadDelegation != null && !workloadDelegationCurrent(job, attempt)) {
            throw new WorkloadDelegationLostBeforeArtifactEffectException();
        }
    }

    private ProcessingJob jobForWorkloadAttempt(ProcessingAttempt attempt) {
        if (attempt == null) throw new WorkloadDelegationUnavailableException();
        return jobStore.find(attempt.tenantId(), attempt.jobId())
                .orElseThrow(WorkloadDelegationUnavailableException::new);
    }

    private boolean markWorkloadDelegationNoEffect(ProcessingJob job, String failureCode) {
        if (!jobStore.durable()) return false;
        try {
            ProcessingJob latest = jobStore.find(job.tenantId(), job.jobId()).orElse(job);
            // The create and resolve paths may both observe the same denial.
            if (latest.status() == JobStatus.FAILED && failureCode.equals(latest.failureCode())
                    && "NO_EFFECT_PROVEN".equals(latest.result().get("providerOutcome"))
                    && "DENIED".equals(latest.result().get("workloadDecision"))) return true;
            if (latest.status() == JobStatus.ACCEPTED) {
                ProcessingJob failed = transition(latest, JobStatus.FAILED,
                        Map.of("providerOutcome", "NO_EFFECT_PROVEN", "workloadDecision", "DENIED"), failureCode);
                if (latest.jobType() == JobType.TRANSCODE
                        && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(latest.canonicalTargetOperationRef())) {
                    jobStore.failReservedTranscode(latest, failed, lifecycleEvent(latest, failed, "INTERNAL"));
                } else {
                    jobStore.failUnclaimedJob(latest, failed);
                }
                return true;
            }
        } catch (RuntimeException failure) {
            audit.error("MEDIA_WORKLOAD_DELEGATION_NO_EFFECT_PERSIST_FAILED tenantId={} jobId={} failureType={}",
                    job.tenantId(), job.jobId(), failure.getClass().getSimpleName());
        }
        return false;
    }

    /**
     * Keeps STT outside the generic job lane until a real qualified profile, rights authority,
     * and immutable transcript-version store are composed. This gate runs before job creation.
     */
    private MediaSourceAuthorizationContracts.Evidence admitSpeechToTextOrThrow(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        MediaSpeechToTextAdmission.Request speechRequest = speechRequest(request);
        MediaSpeechToTextAdmission.Profile profile = null;
        try {
            profile = provider.speechToTextProfile()
                    .filter(candidate -> candidate.providerId().equals(provider.providerId()))
                    .filter(candidate -> candidate.providerVersion().equals(provider.providerVersion()))
                    .filter(candidate -> candidate.profileId().equals(speechRequest.profileId()))
                    .orElse(null);
        } catch (RuntimeException unavailable) {
            // The evaluator reports an absent profile as a typed pre-job refusal.
        }

        MediaSourceAuthorizationContracts.Request authorizationRequest = null;
        MediaSourceAuthorizationContracts.Decision authorizationDecision = null;
        if (artifact != null && speechRequest.expectedArtifactVersion().equals(artifact.version().value())) {
            try {
                authorizationRequest = sourceAuthorizationRequest(request, artifact, provider);
                if (sourceAuthorizationAuthority != null && sourceAuthorizationAuthority.ready()) {
                    final MediaSourceAuthorizationContracts.Request resolving = authorizationRequest;
                    authorizationDecision = MediaRightsConsentComposition.withJobParameters(
                            request.parameters(),
                            () -> sourceAuthorizationAuthority.resolve(resolving, authenticated));
                }
            } catch (RuntimeException unavailable) {
                authorizationDecision = new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
            }
        }

        ConsentDecision consent = consentForSourceAuthorization(
                request, provider, authorizationDecision == null ? null : authorizationDecision.evidence());
        boolean transcriptStoreReady = transcriptStore != null
                && transcriptStore.ready()
                && transcriptStore.productionEligible();
        MediaSpeechToTextAdmission.Decision decision = MediaSpeechToTextAdmission.evaluate(
                speechRequest,
                artifact,
                profile,
                consent,
                authorizationRequest,
                authorizationDecision,
                hasExactSourceClockMetadata(artifact,
                        authorizationDecision == null ? null : authorizationDecision.evidence()),
                transcriptStoreReady,
                clock, sttLanguageQualifications);
        if (decision.disposition() != MediaSpeechToTextAdmission.Disposition.ADMITTED) {
            throw notAdmitted(decision);
        }
        MediaSourceAuthorizationContracts.Evidence evidence = authorizationDecision.evidence();
        if (config.productionLike() && (sourceAuthorizationAuthority == null
                || !sourceAuthorizationAuthority.productionEligible())) {
            throw notAdmitted(new MediaSpeechToTextAdmission.Decision(
                    MediaSpeechToTextAdmission.Disposition.NOT_ADMITTED,
                    List.of(MediaSpeechToTextAdmission.Reason.RIGHTS_AUTHORITY_UNAVAILABLE)));
        }
        return evidence;
    }

    /**
     * Evidence-bearing source-rights admission for the Wave-2 VISION and MULTIMODAL job
     * types. Authorization, evidence binding, consent evaluation and the immutable source
     * check reuse the exact STT machinery; the operation scope is the job type token a
     * source-owner must have registered. A multimodal request additionally requires a
     * durable operation spec bound to the exact artifact, request and principal.
     */
    private MediaSourceAuthorizationContracts.Evidence admitWave2SourceOperationOrThrow(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (request.requestedArtifactVersion().isEmpty()
                && (config.productionLike() || sourceAuthorizationAuthority != null)) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE,
                    request.jobType().name());
        }
        MediaSourceAuthorizationContracts.Request authorizationRequest =
                sourceAuthorizationRequest(request, artifact, provider);
        MediaSourceAuthorizationContracts.Decision authorizationDecision;
        try {
            authorizationDecision = sourceAuthorizationAuthority != null
                    && sourceAuthorizationAuthority.ready()
                    ? MediaRightsConsentComposition.withJobParameters(request.parameters(),
                            () -> sourceAuthorizationAuthority.resolve(authorizationRequest, authenticated))
                    : new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        } catch (RuntimeException unavailable) {
            authorizationDecision = new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        if (authorizationDecision == null
                || authorizationDecision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                || authorizationDecision.evidence() == null) {
            throw wave2NotAdmitted(request.jobType(), authorizationDecision);
        }
        MediaSourceAuthorizationContracts.Evidence evidence = authorizationDecision.evidence();
        final com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification sourceClassification;
        try {
            sourceClassification = com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.valueOf(
                    artifact.classification().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException malformedClassification) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "immutable source classification is missing or invalid");
        }
        if (!request.governanceContext().classification().isAtLeast(sourceClassification)) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "request classification cannot lower the immutable source classification");
        }
        if (!evidence.matches(authorizationRequest) || !evidence.currentAt(clock)
                || !evidence.tenantId().equals(artifact.tenantId())
                || !evidence.principalId().equals(artifact.principalId())
                || !evidence.artifactId().equals(artifact.artifactId())
                || !evidence.sourceVersion().equals(artifact.version())
                || !evidence.sourceVersionId().equals(artifact.versionId())
                || !evidence.sourceSha256().equals(artifact.sha256())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "source rights evidence does not match the exact immutable request");
        }
        ConsentDecision consent = consentForSourceAuthorization(request, provider, evidence);
        boolean consentRequired = evidence.humanConsentDisposition()
                == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                || provider.processingBoundary() == ProcessingBoundary.EXTERNAL;
        if (consentRequired && !sourceConsentCurrent(
                consent, evidence, request.governanceContext(), request.parameters())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "source-bound consent is missing, stale, or revoked");
        }
        if (config.productionLike() && (sourceAuthorizationAuthority == null
                || !sourceAuthorizationAuthority.productionEligible())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    request.jobType().name(),
                    "source rights authority is not eligible for production admission");
        }
        if (request.jobType()
                == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL) {
            validateMultimodalOperationSpec(request, artifact);
        }
        return evidence;
    }

    /**
     * Validates the durable multimodal operation spec before any parent or child effect:
     * the spec must bind the exact request and immutable artifact, and every declared
     * child source must resolve to an unexpired principal-owned artifact at its pinned
     * version. Child processing rights are re-admitted independently inside each child job.
     */
    private void validateMultimodalOperationSpec(
            ProcessingJobRequest request, MediaArtifact artifact) {
        com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec;
        try {
            spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                    .from(request);
        } catch (IllegalArgumentException malformed) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "multimodal operation spec is missing or malformed: "
                            + malformed.getMessage());
        }
        if (spec == null || !spec.matchesRequest(request, artifact)) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "multimodal operation spec does not bind the exact immutable source");
        }
        if (!spec.operationRef().equals(request.canonicalTargetOperationRef())
                || !Long.valueOf(spec.operationVersion()).equals(request.canonicalTargetOperationVersion())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                    "canonical target operation binding is missing or differs from the validated multimodal operation");
        }
        boolean crossModal = "media.operation.capability.media-multimodal-analyze-cross-modal".equals(spec.operationRef());
        for (var child : spec.children()) {
            if (crossModal && spec.boundChildVersionId(child.childKey()).isEmpty()) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                        "cross-modal child requires an exact opaque artifact version");
            }
            Optional<MediaArtifact> childSource = crossModal
                    ? spec.boundChildVersionId(child.childKey()).flatMap(versionId -> artifact(
                            request.tenantId(), request.principalId(),
                            new MediaArtifactVersionReference(child.artifactId(), versionId)))
                    : artifactStore.artifact(request.tenantId(), child.artifactId(),
                            new ArtifactVersion(child.artifactVersion()));
            MediaArtifact childArtifact = childSource
                    .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE,
                            "MULTIMODAL"));
            if (!childArtifact.principalId().equals(request.principalId())
                    || !childArtifact.sha256().equals(child.artifactSha256())
                    || !childArtifact.expiresAt().isAfter(clock.instant())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                        "multimodal child source is stale or not owned by the request principal");
            }
        }
    }

    private static MediaCapabilityNotAdmittedException wave2NotAdmitted(
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType,
            MediaSourceAuthorizationContracts.Decision decision) {
        MediaSourceAuthorizationContracts.Status status = decision == null
                ? MediaSourceAuthorizationContracts.Status.UNAVAILABLE : decision.status();
        return switch (status) {
            case DENIED -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED, jobType.name(),
                    "source rights denied this operation");
            case REVOKED -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "source rights were revoked for this operation");
            case STALE -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "source rights decision is stale for this operation");
            case UNAVAILABLE -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "authoritative source rights resolver is unavailable");
            case ALLOWED -> new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "source rights evidence is missing");
        };
    }

    /**
     * Checks the production source-rights authority before provider selection so a missing
     * policy boundary cannot be obscured by, or become distinguishable from, provider
     * availability for an otherwise valid owned artifact.
     */
    private void requireProductionSourceRightsAuthority(
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType) {
        if (!config.productionLike() || !PRODUCTION_SOURCE_RIGHTS_JOB_TYPES.contains(jobType)) return;
        boolean ready = false;
        if (sourceAuthorizationAuthority != null) {
            try {
                ready = sourceAuthorizationAuthority.ready();
            } catch (RuntimeException unavailable) {
                log.debug("Media source rights authority readiness is unavailable", unavailable);
            }
        }
        if (!ready) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "authoritative source rights resolver is unavailable");
        }
        boolean productionEligible;
        try {
            productionEligible = sourceAuthorizationAuthority.productionEligible();
        } catch (RuntimeException unavailable) {
            productionEligible = false;
            log.debug("Media source rights authority production eligibility is unavailable", unavailable);
        }
        if (!productionEligible) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "source rights authority is not eligible for production admission");
        }
    }

    /** Source rights are separate from consent; external effects require current evidence. */
    private void requireSourceRightsAdmission(
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaProcessingProvider provider) {
        if (sourceAuthorization != null) return;
        boolean productionRightsRequired = config.productionLike()
                && PRODUCTION_SOURCE_RIGHTS_JOB_TYPES.contains(jobType);
        if (productionRightsRequired || provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, jobType.name(),
                    "authoritative source rights resolver is unavailable");
        }
    }

    private MediaSourceAuthorizationContracts.Request sourceAuthorizationRequest(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            MediaProcessingProvider provider) {
        return new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), artifact.artifactId(), artifact.version(),
                artifact.sha256(), request.jobType().name(), request.governanceContext().purpose(),
                provider.providerId(), provider.providerVersion(), provider.processingBoundary(),
                provider.processingRegion(), provider.providerDataRetention(), artifact.versionId());
    }

    private ConsentDecision consentForSourceAuthorization(
            ProcessingJobRequest request,
            MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.Evidence evidence) {
        if (evidence == null) return ConsentDecision.unverified();
        boolean humanConsentRequired = evidence.humanConsentDisposition()
                == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED;
        boolean external = provider.processingBoundary() == ProcessingBoundary.EXTERNAL;
        if (!humanConsentRequired && !external) return ConsentDecision.unverified();
        if (consentAuthority == null || !consentAuthority.ready()) return ConsentDecision.unverified();
        try {
            ConsentDecision decision = consentAuthority.verify(
                    request.tenantId(), request.principalId(), request.governanceContext(),
                    "job:" + request.jobType().name());
            Instant now = clock.instant();
            if (decision == null || !decision.activeAt(now)
                    || decision.verifiedAt().isAfter(now.plusSeconds(1))
                    || decision.verifiedAt().plus(MAX_CONSENT_DECISION_AGE).isBefore(now)
                    || (humanConsentRequired
                            && !evidence.consentDecisionId().equals(decision.consentId()))
                    || (external && !request.governanceContext().consentId().equals(decision.consentId()))) {
                return ConsentDecision.unverified();
            }
            return decision;
        } catch (RuntimeException unavailable) {
            return ConsentDecision.unverified();
        }
    }

    /** Re-reads the exact source and current source/policy decision at every effect boundary. */
    MediaSourceAuthorizationContracts.Evidence requireCurrentSourceAuthorization(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.Evidence expectedEvidence,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return currentSourceAuthorization(request, artifact, provider, expectedEvidence, authenticated).evidence();
    }

    record SourceAuthorizationReadback(MediaArtifact source, MediaSourceAuthorizationContracts.Evidence evidence) { }

    SourceAuthorizationReadback currentSourceAuthorization(
            ProcessingJobRequest request, MediaArtifact artifact, MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.Evidence expectedEvidence,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (!WAVE2_SOURCE_RIGHTS_JOB_TYPES.contains(request.jobType())
                && provider.processingBoundary() != ProcessingBoundary.EXTERNAL
                && !config.productionLike()
                && !(request.jobType() == JobType.TRANSCODE && expectedEvidence != null)) {
            return new SourceAuthorizationReadback(artifact, null);
        }
        String operation = request.jobType().name();
        // Local diagnostic jobs retain their development behavior. Every external provider
        // effect and every production modality must carry evidence through this boundary.
        if (expectedEvidence == null && !config.productionLike()
                && provider.processingBoundary() != ProcessingBoundary.EXTERNAL
                && request.jobType()
                        != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT
                && sourceAuthorizationAuthority == null) return new SourceAuthorizationReadback(artifact, null);
        if (expectedEvidence == null || sourceAuthorizationAuthority == null) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                    "source rights authority is unavailable at the provider effect boundary");
        }
        try {
            if (!sourceAuthorizationAuthority.ready()
                    || (config.productionLike() && !sourceAuthorizationAuthority.productionEligible())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                        "source rights authority is not currently eligible");
            }
            MediaArtifact current = artifactStore.artifact(request.tenantId(), MediaArtifactVersionReference.from(artifact))
                    .filter(value -> value.tenantId().equals(request.tenantId()))
                    .filter(value -> value.artifactId().equals(artifact.artifactId()))
                    .filter(value -> value.principalId().equals(request.principalId()))
                    .filter(value -> value.versionId().equals(artifact.versionId()))
                    .filter(value -> value.sha256().equals(artifact.sha256()))
                    .filter(value -> value.expiresAt().isAfter(clock.instant()))
                    .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE,
                            operation));
            MediaSourceAuthorizationContracts.Request authorizationRequest =
                    sourceAuthorizationRequest(request, current, provider);
            if (request.jobType() == JobType.MULTIMODAL
                    && (!(provider instanceof com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider multimodal)
                        || !multimodal.admits(request, current, authenticated, clock.instant()))) {
                throw new SecurityException("Current multimodal qualification is unavailable");
            }
            if (!expectedEvidence.matches(authorizationRequest)
                    || !expectedEvidence.currentAt(clock)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                        "source rights evidence is mismatched or expired");
            }
            MediaSourceAuthorizationContracts.Decision refreshed =
                    MediaRightsConsentComposition.withJobParameters(request.parameters(),
                            () -> sourceAuthorizationAuthority.revalidate(
                                    authorizationRequest, expectedEvidence, authenticated));
            if (refreshed == null
                    || refreshed.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || !sameAuthorityBinding(expectedEvidence, refreshed.evidence())
                    || !refreshed.evidence().matches(authorizationRequest)
                    || !refreshed.evidence().currentAt(clock)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                        "source rights or Shared policy changed, expired, or was revoked");
            }
            boolean consentRequired = expectedEvidence.humanConsentDisposition()
                    == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                    || expectedEvidence.processingBoundary() == ProcessingBoundary.EXTERNAL;
            if (consentRequired && !sourceConsentCurrent(
                    consentForSourceAuthorization(request, provider, expectedEvidence), expectedEvidence,
                    request.governanceContext(), request.parameters())) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                        "source-bound consent is missing, stale, or revoked");
            }
            return new SourceAuthorizationReadback(current, refreshed.evidence());
        } catch (MediaCapabilityNotAdmittedException denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, operation,
                    "source rights revalidation is unavailable");
        }
    }

    private boolean sourceConsentCurrent(
            ConsentDecision consent,
            MediaSourceAuthorizationContracts.Evidence evidence,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext governance,
            Map<String, Object> parameters) {
        Instant now = clock.instant();
        boolean humanConsentRequired = evidence.humanConsentDisposition()
                == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED;
        boolean external = evidence.processingBoundary() == ProcessingBoundary.EXTERNAL;
        boolean biometricRequested = requestsBiometricProcessing(parameters)
                || governance.biometricSensitivity() != BiometricSensitivity.NONE;
        return consent != null
                && consent.activeAt(now)
                && !consent.verifiedAt().isAfter(now.plusSeconds(1))
                && !consent.verifiedAt().plus(MAX_CONSENT_DECISION_AGE).isBefore(now)
                && (!humanConsentRequired || evidence.consentDecisionId().equals(consent.consentId()))
                && consent.permitsPurpose(evidence.purpose())
                && (!external || governance.externalProcessingAllowed())
                && consent.permitsRegion(evidence.processingRegion())
                && governance.permitsRegion(evidence.processingRegion())
                && governance.consentId().equals(consent.consentId())
                && consent.permitsProviderRetention(evidence.providerRetention())
                && (evidence.providerRetention() == com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE
                        || governance.providerRetentionAllowed())
                && (!governance.biometricProcessingAllowed() || consent.biometricProcessingAllowed())
                && (!biometricRequested
                        || (governance.biometricProcessingAllowed() && consent.biometricProcessingAllowed()))
                && (!external || consent.externalProcessingAllowed());
    }

    private static boolean sameAuthorityBinding(
            MediaSourceAuthorizationContracts.Evidence expected,
            MediaSourceAuthorizationContracts.Evidence refreshed) {
        return refreshed != null
                && expected.decisionId().equals(refreshed.decisionId())
                && expected.tenantId().equals(refreshed.tenantId())
                && expected.principalId().equals(refreshed.principalId())
                && expected.sourceOwnerId().equals(refreshed.sourceOwnerId())
                && expected.artifactId().equals(refreshed.artifactId())
                && expected.sourceVersion().equals(refreshed.sourceVersion())
                && expected.sourceVersionId().equals(refreshed.sourceVersionId())
                && expected.sourceSha256().equals(refreshed.sourceSha256())
                && expected.operation().equals(refreshed.operation())
                && expected.purpose().equals(refreshed.purpose())
                && expected.providerId().equals(refreshed.providerId())
                && expected.providerVersion().equals(refreshed.providerVersion())
                && expected.processingBoundary() == refreshed.processingBoundary()
                && expected.processingRegion().equals(refreshed.processingRegion())
                && expected.providerRetention() == refreshed.providerRetention()
                && expected.rightsDecisionId().equals(refreshed.rightsDecisionId())
                && expected.policyDecisionId().equals(refreshed.policyDecisionId())
                && expected.policyVersion().equals(refreshed.policyVersion())
                && expected.sourceKind() == refreshed.sourceKind()
                && expected.humanConsentDisposition() == refreshed.humanConsentDisposition()
                && expected.consentDecisionId().equals(refreshed.consentDecisionId())
                && expected.sourceClockEvidenceRef().equals(refreshed.sourceClockEvidenceRef())
                && expected.revocationEpoch() == refreshed.revocationEpoch();
    }

    private static MediaSpeechToTextAdmission.Request speechRequest(ProcessingJobRequest request) {
        Map<String, Object> parameters = request.parameters();
        Object rawIntent = parameters.get("languageIntent");
        MediaSpeechToTextAdmission.LanguageMode mode = null;
        String languageTag = "";
        if (rawIntent instanceof Map<?, ?> intent) {
            Object rawMode = intent.get("mode");
            if (rawMode instanceof String value) {
                try {
                    mode = MediaSpeechToTextAdmission.LanguageMode.valueOf(value);
                } catch (IllegalArgumentException ignored) {
                    mode = null;
                }
            }
            Object rawTag = intent.get("languageTag");
            if (rawTag instanceof String value) languageTag = value;
        }
        return new MediaSpeechToTextAdmission.Request(
                request.expectedArtifactVersion(),
                stringParameter(parameters, "profileId"),
                stringParameter(parameters, "profileVersion"),
                stringParameter(parameters, "profileConfigurationDigest"),
                mode,
                languageTag);
    }

    /** Recheck language evidence at the actual provider boundary, including expiry while queued. */
    private void requireCurrentSttLanguageQualification(ProcessingJobRequest request, MediaProcessingProvider provider) {
        if (request.jobType() != JobType.SPEECH_TO_TEXT) return;
        var speech = speechRequest(request);
        MediaSpeechToTextAdmission.Profile profile;
        try {
            profile = provider.speechToTextProfile().filter(value -> value.providerId().equals(provider.providerId())
                    && value.providerVersion().equals(provider.providerVersion())
                    && value.profileId().equals(speech.profileId()) && value.profileVersion().equals(speech.profileVersion())
                    && value.configurationDigest().equals(speech.profileConfigurationDigest())
                    && value.qualification() == MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED).orElse(null);
        } catch (RuntimeException unavailable) {
            profile = null;
        }
        Instant now = clock.instant();
        boolean qualified = profile != null && (speech.languageMode() == MediaSpeechToTextAdmission.LanguageMode.EXPLICIT
                ? profile.supportedLanguageTags().stream().anyMatch(tag -> tag.equalsIgnoreCase(speech.languageTag()))
                        && sttLanguageQualifications.admits(profile, speech.languageTag(), now)
                : speech.languageMode() == MediaSpeechToTextAdmission.LanguageMode.AUTO_REQUESTED
                        && profile.autoDetectionQualified() && !profile.supportedLanguageTags().isEmpty());
        if (qualified && speech.languageMode() == MediaSpeechToTextAdmission.LanguageMode.AUTO_REQUESTED) {
            for (String tag : profile.supportedLanguageTags()) {
                if (!sttLanguageQualifications.admits(profile, tag, now)) { qualified = false; break; }
            }
        }
        if (!qualified) throw new MediaSpeechToTextAdmission.NotAdmittedException(new MediaSpeechToTextAdmission.Decision(
                MediaSpeechToTextAdmission.Disposition.NOT_ADMITTED,
                List.of(MediaSpeechToTextAdmission.Reason.LANGUAGE_NOT_INDIVIDUALLY_QUALIFIED)));
    }

    static boolean hasExactSourceClockMetadata(
            MediaArtifact artifact, MediaSourceAuthorizationContracts.Evidence evidence) {
        if (artifact == null || evidence == null
                || !artifact.tenantId().equals(evidence.tenantId())
                || !artifact.principalId().equals(evidence.principalId())
                || !artifact.artifactId().equals(evidence.artifactId())
                || !artifact.versionId().equals(evidence.sourceVersionId())
                || !artifact.version().equals(evidence.sourceVersion())
                || !artifact.sha256().equals(evidence.sourceSha256())) return false;
        var clock = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                .declaredSourceClock(artifact.metadata());
        return clock.isPresent() && clock.orElseThrow().durationTicks() > 0
                && clock.orElseThrow().mappingEvidenceRef().equals(evidence.sourceClockEvidenceRef())
                && com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                        .declaredSourceClockEpoch(artifact.metadata()).isPresent();
    }

    private static String stringParameter(Map<String, Object> parameters, String key) {
        Object value = parameters.get(key);
        return value instanceof String text ? text : "";
    }

    private static MediaSpeechToTextAdmission.NotAdmittedException notAdmitted(
            MediaSpeechToTextAdmission.Decision decision) {
        return new MediaSpeechToTextAdmission.NotAdmittedException(decision);
    }

    /** @deprecated A tenant-scoped read is insufficient where jobs belong to principals. */
    @Deprecated
    public Optional<ProcessingJob> job(String tenantId, String jobId) {
        throw new SecurityException("Authenticated principal is required to read a Media job");
    }

    @Override
    public Optional<ProcessingJob> job(String tenantId, String principalId, String jobId) {
        ensureOpen();
        requirePrincipal(principalId);
        Optional<ProcessingJob> owned = jobStore.find(tenantId, jobId)
                .filter(value -> value.tenantId().equals(tenantId) && value.jobId().equals(jobId)
                        && value.principalId().equals(principalId));
        owned.ifPresent(this::requireWorkloadDelegationForDisclosure);
        return owned;
    }

    @Override
    public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot> multimodalSnapshot(
            String tenantId, String principalId, String jobId) {
        return job(tenantId, principalId, jobId)
                .filter(value -> value.jobType() == JobType.MULTIMODAL)
                .flatMap(value -> jobStore.findMultimodalOperationSnapshot(tenantId, jobId));
    }

    /** Creates/replays a DEV_ONLY canonical creative job after its caller has resolved current operation authority. */
    ProcessingJob createCreativeOperationJob(
            CreativeOperationSubmissionSnapshot snapshot, AuthenticatedPrincipal authenticated, String workspaceId) {
        ensureOpen();
        java.util.Objects.requireNonNull(snapshot, "snapshot");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!jobStore.durable() || !jobStore.supportsAtomicAcceptedLifecycleEvent()) {
            throw new CreativeOperationStoreUnavailableException();
        }
        if (!authenticated.tenantId().equals(snapshot.tenantId())
                || !authenticated.principalId().equals(snapshot.principalId())
                || workspaceId == null || !workspaceId.equals(snapshot.workspaceId())) {
            throw new SecurityException("creative operation snapshot does not match the verified actor and workspace");
        }
        List<MediaArtifact> sources = new ArrayList<>();
        for (var stage : snapshot.stages()) {
            for (var input : stage.inputs()) {
                if (input.artifactId().isBlank()) continue;
                MediaArtifactVersionReference exactInput = new MediaArtifactVersionReference(
                        input.artifactId(), input.versionId());
                MediaArtifact source = artifact(snapshot.tenantId(), snapshot.principalId(), exactInput)
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "CREATIVE_INPUT"));
                if (!source.artifactId().equals(input.artifactId())
                        || !source.versionId().equals(input.versionId())
                        || !source.sha256().equals(input.sha256().substring("sha256:".length()))
                        || !source.contentType().equalsIgnoreCase(input.mediaType())) {
                    throw new SecurityException("creative operation input does not match its exact immutable source version");
                }
                sources.add(source);
            }
        }
        if (sources.isEmpty()) throw new IllegalArgumentException("creative operation requires an exact source artifact version");
        String eventClassification = sources.stream().map(MediaArtifact::classification)
                .map(MediaRuntime::acceptedEventClassification)
                .max(Comparator.comparingInt(value -> DataClassification.valueOf(value).ordinal()))
                .orElse(DataClassification.INTERNAL.name());
        Instant acceptedAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        ProcessingJob candidate = new ProcessingJob(
                UUID.randomUUID().toString(), snapshot.requestId(), snapshot.tenantId(), snapshot.principalId(), "",
                JobType.RENDER, "", JobStatus.ACCEPTED, acceptedAt, null, null, Map.of(), "", 1, "",
                snapshot.requestFingerprint(), snapshot.operationRef(), snapshot.operationVersion());
        MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                "media:media.job.accepted:" + candidate.jobId() + ":" + candidate.version(),
                "media.job.accepted", candidate.tenantId(), candidate.principalId(), snapshot.requestId(),
                snapshot.requestId(), "processing-job", candidate.jobId(), candidate.version(), eventClassification,
                acceptedAt, Map.of("jobId", candidate.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        return jobStore.createCreativeOperationJob(candidate, snapshot.requestFingerprint(), snapshot,
                acceptedEvent, workspaceId);
    }

    static final class CreativeOperationStoreUnavailableException extends RuntimeException {
        CreativeOperationStoreUnavailableException() {
            super("creative operation requires the existing durable Media job and lifecycle store");
        }
    }

    Optional<CreativeOperationSubmissionSnapshot> creativeOperationSnapshot(
            String tenantId, String principalId, String workspaceId, String jobId) {
        ensureOpen();
        ProcessingJob job = jobStore.find(tenantId, jobId)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.principalId().equals(principalId)
                        && value.jobType() == JobType.RENDER
                        && CreativeOperationSubmissionSnapshot.supportedJobOperation(
                                value.canonicalTargetOperationRef(),
                                value.canonicalTargetOperationVersion() == null
                                        ? -1L : value.canonicalTargetOperationVersion()))
                .orElse(null);
        if (job == null) return Optional.empty();
        CreativeOperationSubmissionSnapshot snapshot = jobStore
                .findCreativeOperationSubmissionSnapshot(tenantId, jobId).orElse(null);
        if (snapshot == null || !snapshot.workspaceId().equals(workspaceId)
                || !snapshot.requestId().equals(job.requestId())
                || !snapshot.requestFingerprint().equals(job.requestFingerprint())
                || !snapshot.tenantId().equals(tenantId) || !snapshot.principalId().equals(principalId)
                || !snapshot.operationRef().equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(snapshot.operationVersion()).equals(job.canonicalTargetOperationVersion())) {
            return Optional.empty();
        }
        if (!workspaceId.equals(jobStore.lifecycleWorkspaceId(tenantId, jobId).orElse(null))) {
            return Optional.empty();
        }
        return Optional.of(snapshot);
    }

    Optional<ProcessingJob> claimCreativeOperationJob(ProcessingJob observed) {
        Objects.requireNonNull(observed, "observed");
        if (observed.jobType() != JobType.RENDER
                || !CreativeOperationSubmissionSnapshot.supportedJobOperation(
                        observed.canonicalTargetOperationRef(),
                        observed.canonicalTargetOperationVersion() == null
                                ? -1L : observed.canonicalTargetOperationVersion())) {
            throw new SecurityException("durable creative claim is limited to the fixed creative operation allowlist");
        }
        CreativeOperationSubmissionSnapshot acceptedSnapshot = jobStore
                .findCreativeOperationSubmissionSnapshot(observed.tenantId(), observed.jobId()).orElse(null);
        if (acceptedSnapshot == null || !acceptedSnapshot.requestId().equals(observed.requestId())
                || !acceptedSnapshot.requestFingerprint().equals(observed.requestFingerprint())
                || !acceptedSnapshot.principalId().equals(observed.principalId())
                || !acceptedSnapshot.operationRef().equals(observed.canonicalTargetOperationRef())
                || !Long.valueOf(acceptedSnapshot.operationVersion()).equals(observed.canonicalTargetOperationVersion())
                || !acceptedSnapshot.workspaceId().equals(jobStore.lifecycleWorkspaceId(
                        observed.tenantId(), observed.jobId()).orElse(null))) {
            throw new SecurityException("durable creative claim does not match its retained canonical snapshot");
        }
        Duration leaseDuration = config.creativeOperationLeaseDuration();
        Instant now = clock.instant();
        if (observed.status() != JobStatus.ACCEPTED && observed.status() != JobStatus.RUNNING) {
            return Optional.empty();
        }
        if (observed.status() == JobStatus.RUNNING
                && observed.result().get("creativeExecutionLeaseExpiresAtEpochMs") instanceof Number expiry
                && expiry.longValue() > now.toEpochMilli()) {
            return Optional.empty();
        }
        String claimId = UUID.randomUUID().toString();
        Map<String, Object> claim = Map.of("creativeOperationOutcome", "PROCESSING",
                "creativeExecutionClaimId", claimId,
                "creativeExecutionLeaseExpiresAtEpochMs", now.plus(leaseDuration).toEpochMilli());
        ProcessingJob running = new ProcessingJob(observed.jobId(), observed.requestId(), observed.tenantId(),
                observed.principalId(), observed.artifactId(), observed.jobType(), observed.providerId(),
                JobStatus.RUNNING, observed.createdAt(), observed.startedAt() == null ? now : observed.startedAt(),
                null, claim, "", observed.version() + 1, observed.expectedArtifactVersion(),
                observed.requestFingerprint(), observed.canonicalTargetOperationRef(),
                observed.canonicalTargetOperationVersion());
        try {
            return Optional.of(jobStore.update(observed, running));
        } catch (RuntimeException concurrentClaim) {
            ProcessingJob current = jobStore.find(observed.tenantId(), observed.jobId()).orElse(null);
            if (current != null && current.status() == JobStatus.RUNNING) return Optional.empty();
            throw concurrentClaim;
        }
    }

    ProcessingJob startCreativeOperationJob(ProcessingJob accepted) {
        return claimCreativeOperationJob(accepted)
                .orElseThrow(() -> new IllegalStateException("creative operation already has a live durable execution claim"));
    }

    ProcessingJob retryCreativeOperationJobAfterNoOutput(ProcessingJob current) {
        requireCurrentCreativeClaim(current);
        ProcessingJob accepted = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.ACCEPTED, current.createdAt(), null, null,
                Map.of("creativeOperationOutcome", "RETRYABLE_NO_OUTPUT"), "", current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(), current.canonicalTargetOperationRef(),
                current.canonicalTargetOperationVersion());
        return jobStore.update(current, accepted);
    }

    ProcessingJob releaseCreativeOperationClaimForRecovery(ProcessingJob current) {
        requireCurrentCreativeClaim(current);
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("creativeOperationOutcome", "RECOVERY_REQUIRED");
        result.put("creativeExecutionLeaseExpiresAtEpochMs", clock.instant().toEpochMilli());
        ProcessingJob recoverable = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.RUNNING, current.createdAt(), current.startedAt(), null, result, "", current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(), current.canonicalTargetOperationRef(),
                current.canonicalTargetOperationVersion());
        return jobStore.update(current, recoverable);
    }

    ProcessingJob failCreativeOperationJob(ProcessingJob current, String failureCode) {
        requireCurrentCreativeClaim(current);
        String code = failureCode == null ? "CREATIVE_OPERATION_FAILED"
                : failureCode.replaceAll("[^A-Z0-9_:-]", "_");
        ProcessingJob failed = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.FAILED, current.createdAt(), current.startedAt(), clock.instant(),
                Map.of("creativeOperationOutcome", "FAILED"), code, current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(), current.canonicalTargetOperationRef(),
                current.canonicalTargetOperationVersion());
        return jobStore.update(current, failed);
    }

    private static void requireCurrentCreativeClaim(ProcessingJob current) {
        if (current == null || current.status() != JobStatus.RUNNING
                || current.jobType() != JobType.RENDER
                || !CreativeOperationSubmissionSnapshot.supportedJobOperation(
                        current.canonicalTargetOperationRef(),
                        current.canonicalTargetOperationVersion() == null
                                ? -1L : current.canonicalTargetOperationVersion())
                || !(current.result().get("creativeExecutionClaimId") instanceof String claimId)
                || claimId.isBlank()) {
            throw new IllegalStateException("creative job transition requires its current durable execution claim");
        }
    }

    ProcessingJob markCreativeOperationUnknown(ProcessingJob current) {
        if (current.status() == JobStatus.RUNNING) requireCurrentCreativeClaim(current);
        if (current.status() != JobStatus.ACCEPTED && current.status() != JobStatus.RUNNING) return current;
        ProcessingJob unknown = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.OUTCOME_UNKNOWN, current.createdAt(), current.startedAt(), clock.instant(),
                Map.of("creativeOperationOutcome", "UNKNOWN_OUTCOME"), "", current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(), current.canonicalTargetOperationRef(),
                current.canonicalTargetOperationVersion());
        try {
            return jobStore.update(current, unknown);
        } catch (RuntimeException uncertain) {
            return jobStore.find(current.tenantId(), current.jobId()).orElse(current);
        }
    }

    ProcessingJob markCreativeOperationUnknown(ProcessingJob current,
            CreativeOperationSubmissionSnapshot snapshot, List<CreativeOperationStageResult> stageResults) {
        if (current.status() == JobStatus.RUNNING) requireCurrentCreativeClaim(current);
        if (current.status() != JobStatus.ACCEPTED && current.status() != JobStatus.RUNNING) return current;
        Objects.requireNonNull(snapshot, "snapshot");
        stageResults = List.copyOf(Objects.requireNonNull(stageResults, "stageResults"));
        CreativeOperationSubmissionSnapshot retainedSnapshot = jobStore
                .findCreativeOperationSubmissionSnapshot(current.tenantId(), current.jobId()).orElse(null);
        if (retainedSnapshot == null || !retainedSnapshot.equals(snapshot)
                || current.jobType() != JobType.RENDER
                || !current.requestId().equals(snapshot.requestId())
                || !current.requestFingerprint().equals(snapshot.requestFingerprint())
                || !current.tenantId().equals(snapshot.tenantId())
                || !current.principalId().equals(snapshot.principalId())
                || !Objects.equals(current.canonicalTargetOperationRef(), snapshot.operationRef())
                || !Objects.equals(current.canonicalTargetOperationVersion(), snapshot.operationVersion())
                || !snapshot.workspaceId().equals(jobStore.lifecycleWorkspaceId(
                        current.tenantId(), current.jobId()).orElse(null))) {
            throw new SecurityException("creative UNKNOWN disposition does not match its retained canonical job snapshot");
        }
        if (stageResults.size() != snapshot.stages().size()) {
            throw new IllegalArgumentException("creative UNKNOWN disposition must name every accepted stage in order");
        }
        if (stageResults.stream().allMatch(result -> result.disposition() == CreativeStageDisposition.NOT_ADMITTED)) {
            throw new IllegalArgumentException(
                    "a known no-effect NOT_ADMITTED result must use the canonical refusal transition");
        }
        for (int index = 0; index < stageResults.size(); index++) {
            var expected = snapshot.stages().get(index);
            var result = stageResults.get(index);
            if (!expected.operationRef().equals(result.operationRef())
                    || expected.operationVersion() != result.operationVersion()) {
                throw new IllegalArgumentException("creative UNKNOWN result stage does not match its accepted operation");
            }
            if (result.disposition() == CreativeStageDisposition.SUCCEEDED) {
                throw new IllegalArgumentException(
                        "partial successful stages require their exact outputs to be committed before job completion");
            }
        }
        List<Map<String, Object>> retained = stageResults.stream().map(stage -> Map.<String, Object>of(
                "operationRef", stage.operationRef(), "operationVersion", stage.operationVersion(),
                "disposition", stage.disposition().name(), "outputs", stage.outputs(),
                "operationResult", stage.operationResult())).toList();
        ProcessingJob unknown = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.OUTCOME_UNKNOWN, current.createdAt(), current.startedAt(), clock.instant(),
                Map.of("creativeOperationOutcome", "UNKNOWN_OUTCOME", "creativeOperationStageResults", retained,
                        "creativeOperationSnapshotVersion", snapshot.version(), "outputVersionRefs", List.of()), "",
                current.version() + 1, current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
        try {
            return jobStore.update(current, unknown);
        } catch (RuntimeException uncertain) {
            return jobStore.find(current.tenantId(), current.jobId()).orElse(current);
        }
    }

    /** Persists a confirmed no-effect refusal of every accepted stage as a terminal NOT_ADMITTED result. */
    ProcessingJob rejectCreativeOperationJob(ProcessingJob current,
            CreativeOperationSubmissionSnapshot snapshot, List<CreativeOperationStageResult> stageResults,
            String reasonCode) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(snapshot, "snapshot");
        stageResults = List.copyOf(Objects.requireNonNull(stageResults, "stageResults"));
        if (current.status() != JobStatus.ACCEPTED && current.status() != JobStatus.FAILED) {
            throw new IllegalStateException("creative NOT_ADMITTED result requires an accepted no-effect job");
        }
        CreativeOperationSubmissionSnapshot retained = jobStore
                .findCreativeOperationSubmissionSnapshot(current.tenantId(), current.jobId()).orElse(null);
        if (retained == null || !retained.samePersistedValue(snapshot)
                || current.jobType() != JobType.RENDER
                || !current.requestId().equals(snapshot.requestId())
                || !current.requestFingerprint().equals(snapshot.requestFingerprint())
                || !current.tenantId().equals(snapshot.tenantId())
                || !current.principalId().equals(snapshot.principalId())
                || !Objects.equals(current.canonicalTargetOperationRef(), snapshot.operationRef())
                || !Objects.equals(current.canonicalTargetOperationVersion(), snapshot.operationVersion())
                || !snapshot.workspaceId().equals(jobStore.lifecycleWorkspaceId(
                        current.tenantId(), current.jobId()).orElse(null))) {
            throw new SecurityException("creative NOT_ADMITTED result does not match its retained canonical job snapshot");
        }
        if (stageResults.size() != snapshot.stages().size()) {
            throw new IllegalArgumentException("creative NOT_ADMITTED result must name every accepted stage in order");
        }
        List<Map<String, Object>> retainedStageResults = new ArrayList<>();
        for (int index = 0; index < stageResults.size(); index++) {
            var expected = snapshot.stages().get(index);
            var result = stageResults.get(index);
            if (!expected.operationRef().equals(result.operationRef())
                    || expected.operationVersion() != result.operationVersion()
                    || result.disposition() != CreativeStageDisposition.NOT_ADMITTED
                    || !result.outputs().isEmpty() || !result.operationResult().isEmpty()
                    || result.outputRegistrationReceipt() != null) {
                throw new IllegalArgumentException(
                        "creative NOT_ADMITTED result must contain one exact no-effect disposition per stage");
            }
            retainedStageResults.add(Map.of("operationRef", result.operationRef(),
                    "operationVersion", result.operationVersion(), "disposition", result.disposition().name(),
                    "outputs", List.of(), "operationResult", Map.of()));
        }
        String code = reasonCode == null ? "CREATIVE_OPERATION_NOT_ADMITTED"
                : reasonCode.replaceAll("[^A-Z0-9_:-]", "_");
        if (code.isBlank()) code = "CREATIVE_OPERATION_NOT_ADMITTED";
        Map<String, Object> result = Map.of("creativeOperationOutcome", "NOT_ADMITTED",
                "creativeOperationStageResults", List.copyOf(retainedStageResults),
                "creativeOperationSnapshotVersion", snapshot.version(), "outputVersionRefs", List.of());
        if (current.status() == JobStatus.FAILED) {
            if (Objects.equals(current.failureCode(), code) && sameCreativeJson(current.result(), result)) return current;
            throw new IllegalStateException("creative job already has a different terminal no-effect result");
        }
        ProcessingJob failed = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.FAILED, current.createdAt(), current.startedAt(), clock.instant(), result,
                code, current.version() + 1, current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
        return jobStore.update(current, failed);
    }

    ProcessingJob completeCreativeOperationJob(
            ProcessingJob current, CreativeOperationSubmissionSnapshot snapshot,
            List<CreativeOperationStageResult> stageResults) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(snapshot, "snapshot");
        stageResults = List.copyOf(Objects.requireNonNull(stageResults, "stageResults"));
        CreativeOperationSubmissionSnapshot retained = jobStore
                .findCreativeOperationSubmissionSnapshot(current.tenantId(), current.jobId()).orElse(null);
        if (retained == null || !retained.samePersistedValue(snapshot)
                || current.jobType() != JobType.RENDER
                || !current.requestId().equals(snapshot.requestId())
                || !current.requestFingerprint().equals(snapshot.requestFingerprint())
                || !current.tenantId().equals(snapshot.tenantId())
                || !current.principalId().equals(snapshot.principalId())
                || !Objects.equals(current.canonicalTargetOperationRef(), snapshot.operationRef())
                || !Objects.equals(current.canonicalTargetOperationVersion(), snapshot.operationVersion())
                || !snapshot.workspaceId().equals(jobStore.lifecycleWorkspaceId(
                        current.tenantId(), current.jobId()).orElse(null))) {
            throw new SecurityException("creative completion does not match its retained canonical job snapshot");
        }
        if (current.status() == JobStatus.COMPLETED) {
            if (sameCreativeJson(current.result().get("creativeOperationStageResults"),
                            creativeStageResultSnapshots(stageResults))
                    && sameCreativeJson(current.result().get("creativeOutputRegistrationReceipts"),
                            creativeOutputRegistrationReceiptSnapshots(stageResults))) return current;
            throw new IllegalStateException("creative job already has a different exact terminal result");
        }
        if (current.status() != JobStatus.RUNNING && current.status() != JobStatus.ACCEPTED) {
            throw new IllegalStateException("creative job cannot claim success from its current durable state");
        }
        if (current.status() == JobStatus.RUNNING) requireCurrentCreativeClaim(current);
        if (stageResults.size() != snapshot.stages().size()) {
            throw new IllegalArgumentException("creative stage results must match every accepted ordered stage");
        }
        List<CreativeOutputVersionRef> allOutputs = new ArrayList<>();
        Map<String, CreativeOutputVersionRef> priorOutputs = new LinkedHashMap<>();
        for (int stageIndex = 0; stageIndex < stageResults.size(); stageIndex++) {
            var stage = snapshot.stages().get(stageIndex);
            var stageResult = stageResults.get(stageIndex);
            for (var input : stage.inputs()) {
                if (!input.sourceOutputSlotRef().isBlank()
                        && !priorOutputs.containsKey(input.sourceOutputSlotRef())) {
                    throw new IllegalArgumentException(
                            "creative stage result omitted the exact output version consumed by its next stage");
                }
            }
            if (!stage.operationRef().equals(stageResult.operationRef())
                    || stage.operationVersion() != stageResult.operationVersion()
                    || stageResult.disposition() != CreativeStageDisposition.SUCCEEDED
                    || stageResult.outputs().size() != stage.outputSlots().size()) {
                throw new IllegalArgumentException("creative stage result does not match its accepted exact operation and slots");
            }
            validateCreativeOperationResultEnvelope(snapshot, stage, stageResult, priorOutputs);
            for (int index = 0; index < stageResult.outputs().size(); index++) {
                CreativeOutputVersionRef output = stageResult.outputs().get(index);
                var expected = stage.outputSlots().get(index);
                if (!output.slotId().equals(expected.slotId())
                        || !output.artifactType().equals(expected.artifactType())
                        || !output.mediaType().equals(expected.mediaType())) {
                    throw new IllegalArgumentException("creative output reference does not match its accepted typed slot/result");
                }
                MediaArtifact artifact = artifact(current.tenantId(), current.principalId(),
                                new MediaArtifactVersionReference(output.artifactId(), output.versionId()))
                        .orElseThrow(() -> new IllegalStateException("exact creative output version is unavailable"));
                if (!artifact.artifactId().equals(output.artifactId())
                        || !artifact.versionId().equals(output.versionId())
                        || !artifact.sha256().equals(output.sha256().substring("sha256:".length()))
                        || artifact.sizeBytes() != output.byteLength()
                        || !artifact.contentType().equalsIgnoreCase(output.mediaType())
                        || !stage.operationRef().equals(artifact.metadata().get("operationRef"))
                        || !current.jobId().equals(artifact.metadata().get("canonicalJobId"))
                        || !Objects.equals(stage.binding(), artifact.metadata().get("operationBinding"))) {
                    throw new IllegalStateException("creative output artifact does not match its exact typed result reference");
                }
                try {
                    var receipt = copyArtifactContent(current.tenantId(), current.principalId(), artifact.artifactId(),
                            ArtifactVersion.fromSha256(artifact.sha256()), java.io.OutputStream.nullOutputStream(),
                            output.byteLength()).orElseThrow(() -> new IllegalStateException(
                                    "exact creative output bytes are unavailable"));
                    if (!receipt.sha256().equals(output.sha256().substring("sha256:".length()))
                            || receipt.bytesCopied() != output.byteLength()) {
                        throw new IllegalStateException("exact creative output bytes do not match their typed reference");
                    }
                } catch (java.io.IOException unavailable) {
                    throw new IllegalStateException("exact creative output bytes could not be read", unavailable);
                }
                allOutputs.add(output);
                priorOutputs.put(output.slotId(), output);
            }
        }
        List<Map<String, Object>> retainedStageResults = creativeStageResultSnapshots(stageResults);
        List<Map<String, Object>> retainedRegistrationResults =
                creativeOutputRegistrationReceiptSnapshots(stageResults);
        List<String> outputRefs = allOutputs.stream().map(output -> output.artifactId() + "@" + output.versionId())
                .sorted().toList();
        Map<String, Object> result = Map.of("creativeOperationOutcome", "SUCCEEDED",
                "creativeOperationResult", stageResults.getLast().operationResult(),
                "creativeOperationStageResults", retainedStageResults, "outputVersionRefs", outputRefs,
                "creativeOutputRegistrationReceipts", retainedRegistrationResults,
                "creativeOperationSnapshotVersion", snapshot.version());
        ProcessingJob completed = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.COMPLETED, current.createdAt(), current.startedAt(), clock.instant(), result, "",
                current.version() + 1, current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
        return jobStore.update(current, completed);
    }

    /** Persists the DEV-only J13 rig outcome without fabricating P1 output-registration receipts or admission. */
    ProcessingJob completeDevJ13RigRenderJob(ProcessingJob current,
            CreativeOperationSubmissionSnapshot snapshot, MediaDevRigRuntime.Render render,
            Map<String, Object> operationResult) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(render, "render");
        Objects.requireNonNull(operationResult, "operationResult");
        requireJ13RigJobBinding(current, snapshot);
        if (current.status() == JobStatus.COMPLETED) {
            Map<String, Object> stored = verifiedDevJ13RigOperationResult(current).orElseThrow(() ->
                    new IllegalStateException("completed J13 job has no exact DEV-only result"));
            if (sameCreativeJson(stored, operationResult)) return current;
            throw new IllegalStateException("completed J13 job already has a different terminal result");
        }
        if (current.status() != JobStatus.RUNNING) {
            throw new IllegalStateException("J13 completion requires the current claimed creative job");
        }
        if (render.scene() == null) {
            throw new IllegalStateException("J13 completion requires its persisted exact scene descriptor");
        }
        requireCurrentCreativeClaim(current);
        if (snapshot.stages().size() != 3
                || !CreativeOperationSubmissionSnapshot.ANIMATION_3D_OPERATION_REF
                        .equals(snapshot.stages().get(0).operationRef())
                || !CreativeOperationSubmissionSnapshot.COMPOSITED_VIDEO_OPERATION_REF
                        .equals(snapshot.stages().get(1).operationRef())
                || !CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF
                        .equals(snapshot.stages().get(2).operationRef())) {
            throw new SecurityException("J13 result requires the exact 3D, video and spatial stage snapshot");
        }
        validateDevJ13Output(snapshot, current, "scene", snapshot.stages().get(0), render.scene(),
                "versioned-animation-scene-or-edit");
        validateDevJ13Output(snapshot, current, "video", snapshot.stages().get(1), render.video(),
                "declared-animation-output-artifact");
        validateDevJ13Output(snapshot, current, "glb", snapshot.stages().get(2), render.glb(),
                "governed-artifact-reference-or-lifecycle-observation");
        validateDevJ13Output(snapshot, current, "manifest", null, render.manifest(),
                "media.dev.rig-render-manifest.v1");
        validateDevJ13ResultEnvelope(current, snapshot, render, operationResult);
        validateDevJ13SceneInput(render.video(), render.scene());
        validateDevJ13SceneInput(render.glb(), render.scene());
        List<String> outputRefs = List.of(render.scene(), render.manifest(), render.video(), render.glb()).stream()
                .map(output -> output.artifactId() + "@" + output.versionId()).sorted().toList();
        Map<String, Object> result = Map.of("creativeOperationOutcome", "DEV_ONLY_SUCCEEDED",
                "creativeOperationResult", operationResult,
                "creativeOperationStageResults", operationResult.get("stageResults"),
                "creativeOperationSnapshotVersion", snapshot.version(), "outputVersionRefs", outputRefs);
        ProcessingJob completed = new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                JobStatus.COMPLETED, current.createdAt(), current.startedAt(), clock.instant(), result, "",
                current.version() + 1, current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
        return jobStore.update(current, completed);
    }

    /** Returns only an exact J13 result whose immutable snapshot, artifact identities and stored bytes still agree. */
    Optional<Map<String, Object>> verifiedDevJ13RigOperationResult(ProcessingJob job) {
        if (job == null || job.status() != JobStatus.COMPLETED
                || !CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF
                        .equals(job.canonicalTargetOperationRef())
                || !"DEV_ONLY_SUCCEEDED".equals(job.result().get("creativeOperationOutcome"))) {
            return Optional.empty();
        }
        String workspaceId = jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElse(null);
        if (workspaceId == null) return Optional.empty();
        CreativeOperationSubmissionSnapshot snapshot = creativeOperationSnapshot(job.tenantId(), job.principalId(),
                workspaceId, job.jobId()).orElse(null);
        if (snapshot == null || snapshot.stages().size() != 3) return Optional.empty();
        Object rawResult = job.result().get("creativeOperationResult");
        if (!(rawResult instanceof Map<?, ?> raw)) return Optional.empty();
        Map<String, Object> result = stringMap(raw);
        MediaArtifact scene = resultArtifact(job, result, "scene", "versioned-animation-scene-or-edit",
                snapshot.stages().get(0));
        MediaArtifact manifest = resultArtifact(job, result, "manifest", "media.dev.rig-render-manifest.v1", null);
        MediaArtifact video = resultArtifact(job, result, "video", "declared-animation-output-artifact",
                snapshot.stages().get(1));
        MediaArtifact glb = resultArtifact(job, result, "glb", "governed-artifact-reference-or-lifecycle-observation",
                snapshot.stages().get(2));
        if (scene == null || manifest == null || video == null || glb == null) return Optional.empty();
        MediaDevRigRuntime.Render render = new MediaDevRigRuntime.Render(video, glb, manifest,
                Map.of(), MediaDevRigRuntime.lineageOf(video), MediaDevRigRuntime.lineageOf(glb), true, scene);
        try {
            validateDevJ13SceneInput(video, scene);
            validateDevJ13SceneInput(glb, scene);
            validateDevJ13ResultEnvelope(job, snapshot, render, result);
            List<String> refs = List.of(scene, manifest, video, glb).stream()
                    .map(output -> output.artifactId() + "@" + output.versionId()).sorted().toList();
            if (!sameCreativeJson(job.result().get("outputVersionRefs"), refs)
                    || !sameCreativeJson(job.result().get("creativeOperationStageResults"), result.get("stageResults"))) {
                return Optional.empty();
            }
            return Optional.of(result);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private void requireJ13RigJobBinding(ProcessingJob job, CreativeOperationSubmissionSnapshot snapshot) {
        CreativeOperationSubmissionSnapshot retained = jobStore
                .findCreativeOperationSubmissionSnapshot(job.tenantId(), job.jobId()).orElse(null);
        if (retained == null || !retained.samePersistedValue(snapshot)
                || job.jobType() != JobType.RENDER
                || !job.requestId().equals(snapshot.requestId())
                || !job.requestFingerprint().equals(snapshot.requestFingerprint())
                || !job.tenantId().equals(snapshot.tenantId()) || !job.principalId().equals(snapshot.principalId())
                || !Objects.equals(job.canonicalTargetOperationRef(), snapshot.operationRef())
                || !Objects.equals(job.canonicalTargetOperationVersion(), snapshot.operationVersion())
                || !snapshot.workspaceId().equals(jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElse(null))) {
            throw new SecurityException("J13 completion does not match its retained canonical job snapshot");
        }
    }

    private void validateDevJ13Output(CreativeOperationSubmissionSnapshot snapshot, ProcessingJob job,
            String slotId, CreativeOperationStageSnapshot stage, MediaArtifact output, String artifactType) {
        CreativeOutputVersionRef expected = new CreativeOutputVersionRef(slotId, artifactType, output.artifactId(),
                output.versionId(), "sha256:" + output.sha256(), output.contentType(), output.sizeBytes());
        MediaArtifact retained = artifact(job.tenantId(), job.principalId(),
                        new MediaArtifactVersionReference(expected.artifactId(), expected.versionId()))
                .orElseThrow(() -> new IllegalStateException("exact J13 output artifact version is unavailable"));
        if (!sameArtifactReadback(output, retained)
                || !output.contentType().equalsIgnoreCase(stage == null ? output.contentType()
                        : stage.outputSlots().getFirst().mediaType())
                || !"DEV_ONLY".equals(output.metadata().get("scope"))
                || !job.jobId().equals(output.metadata().get("canonicalJobId"))
                || !snapshotDigest(snapshot).equals(output.metadata().get("canonicalOperationSnapshotDigest"))) {
            throw new IllegalStateException("J13 output artifact identity differs from its exact canonical job binding");
        }
        if ("manifest".equals(slotId) && !"application/json".equalsIgnoreCase(output.contentType())) {
            throw new IllegalStateException("J13 manifest output must be registered as JSON");
        }
        if (stage != null && (!stage.operationRef().equals(output.metadata().get("operationRef"))
                || !sameCreativeJson(stage.binding(), output.metadata().get("operationBinding")))) {
            throw new IllegalStateException("J13 output artifact does not match its exact accepted stage binding");
        }
        String outputWorkspace = artifactWorkspaceId(job.tenantId(), job.principalId(), output.artifactId(),
                output.versionId()).orElse(null);
        if (!snapshot.workspaceId().equals(outputWorkspace)) {
            throw new IllegalStateException("J13 output artifact is not stored in the accepted workspace");
        }
        try {
            var receipt = copyArtifactContent(job.tenantId(), job.principalId(), output.artifactId(),
                    ArtifactVersion.fromSha256(output.sha256()), java.io.OutputStream.nullOutputStream(),
                    output.sizeBytes()).orElseThrow(() -> new IllegalStateException("J13 output bytes are unavailable"));
            if (!receipt.sha256().equals(output.sha256()) || receipt.bytesCopied() != output.sizeBytes()) {
                throw new IllegalStateException("J13 output bytes differ from their exact registered digest");
            }
        } catch (java.io.IOException unavailable) {
            throw new IllegalStateException("J13 output bytes could not be read", unavailable);
        }
    }

    private MediaArtifact resultArtifact(ProcessingJob job, Map<String, Object> result, String slotId,
            String artifactType, CreativeOperationStageSnapshot stage) {
        Object rawOutputs = result.get("outputs");
        if (!(rawOutputs instanceof List<?> outputs)) return null;
        Map<?, ?> selected = null;
        for (Object raw : outputs) {
            if (raw instanceof Map<?, ?> candidate && slotId.equals(candidate.get("slotId"))) {
                if (selected != null) return null;
                selected = candidate;
            }
        }
        if (selected == null || !artifactType.equals(selected.get("artifactType"))
                || !(selected.get("artifactId") instanceof String artifactId)
                || !(selected.get("versionId") instanceof String versionId)
                || !(selected.get("sha256") instanceof String digest)
                || !(selected.get("mediaType") instanceof String mediaType)
                || !(selected.get("byteLength") instanceof Number length)) return null;
        MediaArtifact artifact = artifact(job.tenantId(), job.principalId(),
                new MediaArtifactVersionReference(artifactId, versionId)).orElse(null);
        if (artifact == null || !artifact.sha256().equals(digest.replaceFirst("^sha256:", ""))
                || !artifact.contentType().equalsIgnoreCase(mediaType) || artifact.sizeBytes() != length.longValue()) return null;
        try {
            validateDevJ13Output(creativeOperationSnapshot(job.tenantId(), job.principalId(),
                    jobStore.lifecycleWorkspaceId(job.tenantId(), job.jobId()).orElseThrow(), job.jobId()).orElseThrow(),
                    job, slotId.equals("manifest") ? "manifest" : slotId, stage, artifact, artifactType);
        } catch (RuntimeException invalid) {
            return null;
        }
        return artifact;
    }

    private static void validateDevJ13SceneInput(MediaArtifact consumingOutput, MediaArtifact scene) {
        List<Map<String, Object>> expected = List.of(outputResultRef(
                "scene", "versioned-animation-scene-or-edit", scene));
        if (!sameCreativeJson(expected, consumingOutput.metadata().get("canonicalOperationInputVersionRefs"))) {
            throw new IllegalStateException("J13 downstream output is not bound to the exact persisted scene version");
        }
    }

    private void validateDevJ13ResultEnvelope(ProcessingJob job, CreativeOperationSubmissionSnapshot snapshot,
            MediaDevRigRuntime.Render render, Map<String, Object> result) {
        if (!"media.dev.j13-rig-operation-result.v1".equals(result.get("schema"))
                || !"DEV_ONLY".equals(result.get("scope"))
                || !"DEV_ONLY_SUCCEEDED".equals(result.get("outcome"))
                || !job.jobId().equals(result.get("jobId"))
                || !job.requestId().equals(result.get("requestId"))
                || !("sha256:" + job.requestFingerprint()).equals(result.get("requestFingerprint"))
                || !snapshot.operationRef().equals(result.get("operationRef"))
                || !Long.valueOf(snapshot.operationVersion()).equals(numberLong(result.get("operationVersion")))
                || !snapshotDigest(snapshot).equals(result.get("snapshotDigest"))
                || !"NOT_ADMITTED".equals(result.get("p1AdmissionDisposition"))
                || !"NOT_EVALUATED".equals(result.get("qualificationDisposition"))) {
            throw new IllegalStateException("J13 DEV result envelope does not match its canonical job and snapshot");
        }
        Map<String, Object> expectedProject = Map.of("projectId", snapshot.projectId(),
                "revisionId", snapshot.projectRevisionId(), "revisionDigest", snapshot.projectRevisionDigest(),
                "workspaceId", snapshot.workspaceId());
        List<Map<String, Object>> expectedSources = snapshot.stages().getFirst().inputs().stream()
                .map(input -> Map.<String, Object>of("slotId", input.slotId(), "artifactId", input.artifactId(),
                        "versionId", input.versionId(), "sha256", input.sha256(), "mediaType", input.mediaType()))
                .toList();
        if (!sameCreativeJson(result.get("project"), expectedProject)) {
            throw new IllegalStateException("J13 result lost its exact project binding");
        }
        if (!sameCreativeJson(result.get("sourceVersions"), expectedSources)) {
            throw new IllegalStateException("J13 result lost its exact source-version bindings");
        }
        List<Map<String, Object>> expectedProfiles = snapshot.stages().stream().map(stage -> Map.of(
                "operationRef", stage.operationRef(), "profileRef", stage.profileRef(),
                "profileVersion", stage.profileVersion(), "configurationDigest", stage.profileConfigurationDigest(),
                "binding", stage.binding())).toList();
        if (!sameCreativePersistedJson(result.get("profiles"), expectedProfiles)) {
            throw new IllegalStateException("J13 result lost its exact profile or coordinate bindings");
        }
        Map<String, Object> expectedOutputs = Map.of(
                "scene", outputResultRef("scene", "versioned-animation-scene-or-edit", render.scene()),
                "manifest", outputResultRef("manifest", "media.dev.rig-render-manifest.v1", render.manifest()),
                "video", outputResultRef("video", "declared-animation-output-artifact", render.video()),
                "glb", outputResultRef("glb", "governed-artifact-reference-or-lifecycle-observation", render.glb()));
        if (!sameCreativeJson(result.get("outputs"), List.of(expectedOutputs.get("scene"),
                expectedOutputs.get("manifest"), expectedOutputs.get("video"), expectedOutputs.get("glb")))) {
            throw new IllegalStateException("J13 result output identities differ from the registered render artifacts");
        }
        List<String> expectedOutputRefs = List.of(render.scene(), render.manifest(), render.video(), render.glb()).stream()
                .map(output -> output.artifactId() + "@" + output.versionId()).sorted().toList();
        if (!sameCreativeJson(result.get("outputVersionRefs"), expectedOutputRefs)) {
            throw new IllegalStateException("J13 result omitted an exact registered artifact version");
        }
        List<Map<String, Object>> expectedStages = List.of(
                Map.of("operationRef", snapshot.stages().get(0).operationRef(), "operationVersion", 1,
                        "disposition", "DEV_ONLY_SUCCEEDED",
                        "output", outputResultRef("scene", "versioned-animation-scene-or-edit", render.scene()),
                        "resultDigest", "sha256:" + render.scene().sha256()),
                Map.of("operationRef", snapshot.stages().get(1).operationRef(), "operationVersion", 1,
                        "disposition", "DEV_ONLY_SUCCEEDED",
                        "output", outputResultRef("video", "declared-animation-output-artifact", render.video()),
                        "resultDigest", "sha256:" + render.video().sha256()),
                Map.of("operationRef", snapshot.stages().get(2).operationRef(), "operationVersion", 1,
                        "disposition", "DEV_ONLY_SUCCEEDED",
                        "output", outputResultRef("glb", "governed-artifact-reference-or-lifecycle-observation", render.glb()),
                        "resultDigest", "sha256:" + render.glb().sha256()));
        if (!sameCreativeJson(result.get("stageResults"), expectedStages)
                || !Objects.equals(result.get("frameSetSha256"), render.manifest().metadata().get("frameSetSha256"))
                || !sameCreativeJson(result.get("lineage"), MediaDevRigRuntime.projectJ13ResultLineage(Map.of(
                        "manifest", MediaDevRigRuntime.lineageOf(render.manifest()),
                        "scene", MediaDevRigRuntime.lineageOf(render.scene()),
                        "video", MediaDevRigRuntime.lineageOf(render.video()),
                        "glb", MediaDevRigRuntime.lineageOf(render.glb()))))) {
            throw new IllegalStateException("J13 result stage, frame or lineage readback is not exact");
        }
    }

    private static Map<String, Object> outputResultRef(String slot, String artifactType, MediaArtifact artifact) {
        return Map.of("slotId", slot, "artifactType", artifactType, "artifactId", artifact.artifactId(),
                "versionId", artifact.versionId(), "sha256", "sha256:" + artifact.sha256(),
                "mediaType", artifact.contentType(), "byteLength", artifact.sizeBytes());
    }

    private static Long numberLong(Object raw) {
        return raw instanceof Number number ? number.longValue() : null;
    }

    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            if (!(key instanceof String text)) throw new IllegalArgumentException("J13 result keys must be strings");
            result.put(text, value);
        });
        return Map.copyOf(result);
    }

    private static String snapshotDigest(CreativeOperationSubmissionSnapshot snapshot) {
        return MediaDevRigRuntime.creativeSnapshotDigest(snapshot);
    }

    static List<Map<String, Object>> creativeStageResultSnapshots(
            List<CreativeOperationStageResult> stageResults) {
        return stageResults.stream().map(stage -> {
            List<Map<String, Object>> outputs = stage.outputs().stream().map(output -> Map.<String, Object>of(
                    "slotId", output.slotId(), "artifactType", output.artifactType(),
                    "artifactId", output.artifactId(), "versionId", output.versionId(),
                    "sha256", output.sha256(), "mediaType", output.mediaType(),
                    "byteLength", output.byteLength())).toList();
            return Map.<String, Object>of("operationRef", stage.operationRef(),
                    "operationVersion", stage.operationVersion(), "outputs", outputs,
                    "operationResult", stage.operationResult());
        }).toList();
    }

    private static List<Map<String, Object>> creativeOutputRegistrationReceiptSnapshots(
            List<CreativeOperationStageResult> stageResults) {
        List<Map<String, Object>> receipts = new ArrayList<>();
        for (int index = 0; index < stageResults.size(); index++) {
            CreativeOutputRegistrationReceipt receipt = stageResults.get(index).outputRegistrationReceipt();
            if (receipt != null) {
                receipts.add(Map.of("stageIndex", index, "operationRef", stageResults.get(index).operationRef(),
                        "operationVersion", stageResults.get(index).operationVersion(),
                        "resultRef", receipt.resultRef(), "operationResult", receipt.operationResult()));
            }
        }
        return List.copyOf(receipts);
    }

    private static boolean sameCreativeJson(Object actual, Object expected) {
        return MediaJobRequestFingerprint.canonicalJson(actual)
                .equals(MediaJobRequestFingerprint.canonicalJson(expected));
    }

    private static boolean sameCreativePersistedJson(Object actual, Object expected) {
        if (actual == expected) return true;
        if (actual == null || expected == null) return false;
        if (actual instanceof Number leftNumber && expected instanceof Number rightNumber) {
            try {
                return new java.math.BigDecimal(leftNumber.toString())
                        .compareTo(new java.math.BigDecimal(rightNumber.toString())) == 0;
            } catch (NumberFormatException invalidNumber) {
                return false;
            }
        }
        if (actual instanceof Map<?, ?> leftMap && expected instanceof Map<?, ?> rightMap) {
            if (!leftMap.keySet().equals(rightMap.keySet())) return false;
            for (Object key : leftMap.keySet()) {
                if (!sameCreativePersistedJson(leftMap.get(key), rightMap.get(key))) return false;
            }
            return true;
        }
        boolean leftArray = actual instanceof List<?> || actual.getClass().isArray();
        boolean rightArray = expected instanceof List<?> || expected.getClass().isArray();
        if (leftArray || rightArray) {
            if (!leftArray || !rightArray) return false;
            int leftSize = actual instanceof List<?> leftList ? leftList.size() : java.lang.reflect.Array.getLength(actual);
            int rightSize = expected instanceof List<?> rightList ? rightList.size() : java.lang.reflect.Array.getLength(expected);
            if (leftSize != rightSize) return false;
            for (int index = 0; index < leftSize; index++) {
                Object leftValue = actual instanceof List<?> leftList ? leftList.get(index)
                        : java.lang.reflect.Array.get(actual, index);
                Object rightValue = expected instanceof List<?> rightList ? rightList.get(index)
                        : java.lang.reflect.Array.get(expected, index);
                if (!sameCreativePersistedJson(leftValue, rightValue)) return false;
            }
            return true;
        }
        return actual.equals(expected);
    }

    /**
     * Validate each fixed P1 operation against its own result schema. These are deliberately
     * separate from CreativeOutputVersionRef: that record is Media's exact registered-byte
     * readback, while operationResult is the operation owner's wire result.
     */
    static void validateCreativeOperationResultEnvelope(
            CreativeOperationSubmissionSnapshot submission,
            MediaRuntimeContracts.CreativeOperationStageSnapshot stage,
            CreativeOperationStageResult stageResult,
            Map<String, CreativeOutputVersionRef> priorOutputs) {
        Map<String, Object> result = stageResult.operationResult();
        String operationRef = stage.operationRef();
        List<String> sourceRefs = creativeStageSourceRefs(stage, priorOutputs);
        if (CreativeOperationSubmissionSnapshot.COMPOSITED_VIDEO_OPERATION_REF.equals(operationRef)) {
            requireCreativeText("SUCCEEDED".equals(result.get("outcome")),
                    "composited-video result must report SUCCEEDED");
            List<?> outputs = creativeResultList(result.get("outputs"), "composited-video outputs");
            requireCreativeText(outputs.size() == 1 && stageResult.outputs().size() == 1,
                    "composited-video must return exactly one declared output");
            CreativeOutputVersionRef exact = stageResult.outputs().getFirst();
            Map<?, ?> declared = creativeResultMap(outputs.getFirst(), "composited-video output");
            Map<?, ?> payload = creativeResultMap(declared.get("payload"), "composited-video output payload");
            requireCreativeText(Objects.equals(declared.get("artifactType"), exact.artifactType())
                            && Objects.equals(exact.artifactType(), stage.outputSlots().getFirst().artifactType())
                            && Objects.equals(payload.get("artifactId"), exact.artifactId())
                            && Objects.equals(payload.get("versionId"), exact.versionId())
                            && Objects.equals(payload.get("sourceRef"), exact.artifactId() + "@" + exact.versionId())
                            && Objects.equals(payload.get("declaredMediaType"), exact.mediaType())
                            && creativeResultLong(payload.get("declaredByteLength"), "declaredByteLength")
                                    == exact.byteLength(),
                    "composited-video P1 pointer must match its exact registered output version");
            Map<?, ?> provenance = creativeResultMap(result.get("provenance"), "composited-video provenance");
            Map<?, ?> profileBinding = creativeResultMap(stage.binding().get("profile"), "accepted video profile binding");
            String profileRef = stage.profileRef() + "@" + stage.profileVersion();
            requireCreativeText(Objects.equals(provenance.get("operationRef"), operationRef)
                            && creativeResultStrings(provenance.get("sourceRefs"), "sourceRefs").equals(sourceRefs)
                            && creativeDateTime(provenance.get("observedAt"), "composited-video observedAt")
                            && Objects.equals(provenance.get("inputDigest"), stage.inputs().getFirst().sha256())
                            && Objects.equals(provenance.get("outputDigest"), exact.sha256())
                            && Objects.equals(provenance.get("profileRef"), profileRef)
                            && Objects.equals(profileBinding.get("profileId"), stage.profileRef())
                            && Objects.equals(profileBinding.get("profileVersion"), stage.profileVersion())
                            && Objects.equals(profileBinding.get("configurationDigest"),
                                    stage.profileConfigurationDigest()),
                    "composited-video provenance must match the accepted operation, inputs, profile and output digest");
            requireCreativeText("UNKNOWN".equals(result.get("implementationState"))
                            && "NOT_EVALUATED".equals(result.get("qualificationState"))
                            && "UNKNOWN".equals(result.get("runtimeAvailability")),
                    "local composited-video result cannot claim implementation or qualification admission");
            return;
        }
        if (CreativeOperationSubmissionSnapshot.ANIMATION_3D_OPERATION_REF.equals(operationRef)) {
            requireCreativeText("SUCCEEDED".equals(result.get("outcome")),
                    "animation-3d result must report SUCCEEDED");
            List<?> outputs = creativeResultList(result.get("outputs"), "animation-3d outputs");
            requireCreativeText(outputs.size() == 1 && stageResult.outputs().size() == 1,
                    "animation-3d must return exactly one versioned scene output");
            CreativeOutputVersionRef exact = stageResult.outputs().getFirst();
            Map<?, ?> declared = creativeResultMap(outputs.getFirst(), "animation-3d output");
            Map<?, ?> payload = creativeResultMap(declared.get("payload"), "animation-3d output payload");
            requireCreativeText(declared.keySet().equals(Set.of("artifactType", "payload"))
                            && payload.keySet().equals(Set.of("kind", "reference"))
                            && Objects.equals(declared.get("artifactType"), "versioned-animation-scene-or-edit")
                            && Objects.equals(exact.artifactType(), "versioned-animation-scene-or-edit")
                            && Objects.equals(payload.get("kind"), "versioned-animation-scene")
                            && Objects.equals(payload.get("reference"), exact.artifactId() + "@" + exact.versionId())
                            && Objects.equals(stage.outputSlots().getFirst().sourceArtifactType(),
                                    "versioned-animation-scene"),
                    "animation-3d P1 scene envelope must resolve to its exact registered scene version");
            Map<?, ?> provenance = creativeResultMap(result.get("provenance"), "animation-3d provenance");
            requireCreativeText(Objects.equals(provenance.get("operationRef"), operationRef)
                            && creativeDateTime(provenance.get("observedAt"), "animation-3d observedAt")
                            && creativeResultStrings(provenance.get("sourceRefs"), "sourceRefs").equals(sourceRefs)
                            && "UNKNOWN".equals(result.get("implementationState"))
                            && "NOT_EVALUATED".equals(result.get("qualificationState"))
                            && "UNKNOWN".equals(result.get("runtimeAvailability")),
                    "animation-3d provenance must match the accepted operation and exact project inputs");
            return;
        }
        if (CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF.equals(operationRef)) {
            validateSpatialExportResult(submission, stage, stageResult, priorOutputs);
            return;
        }
        throw new IllegalArgumentException("creative result operation is outside the fixed result validator allowlist");
    }

    private static void validateSpatialExportResult(
            CreativeOperationSubmissionSnapshot submission,
            MediaRuntimeContracts.CreativeOperationStageSnapshot stage,
            CreativeOperationStageResult stageResult,
            Map<String, CreativeOutputVersionRef> priorOutputs) {
        Map<String, Object> result = stageResult.operationResult();
        requireCreativeText("EXPORTED".equals(result.get("outcome"))
                        && Objects.equals(result.get("operationRef"), stage.operationRef())
                        && Objects.equals(result.get("requestId"), submission.requestId())
                        && result.get("resultDigest") instanceof String digest
                        && digest.matches("sha256:[0-9a-f]{64}")
                        && creativeDateTime(result.get("observedAt"), "spatial-export observedAt"),
                "spatial-export result must bind the exact operation, request, digest and observation time");
        requireCreativeText(result.keySet().equals(Set.of(
                        "outcome", "operationRef", "requestId", "resultDigest", "observedAt", "export")),
                "spatial-export P1 result cannot contain undeclared fields");
        Map<?, ?> export = creativeResultMap(result.get("export"), "spatial-export payload");
        requireCreativeText(stageResult.outputs().size() == 1,
                "spatial-export must return exactly one registered output version");
        CreativeOutputVersionRef exact = stageResult.outputs().getFirst();
        String exactOutputRef = exact.artifactId() + "@" + exact.versionId();
        Map<String, Object> stageBinding = stage.binding();
        String expectedSourceArtifactRef = creativeRequiredResultText(
                stageBinding.get("sourceArtifactRef"), "sourceArtifactRef");
        String expectedSourceVersionRef = creativeRequiredResultText(
                stageBinding.get("sourceArtifactVersionRef"), "sourceArtifactVersionRef");
        String expectedProfileRef = stage.profileRef();
        String expectedProfileVersionRef = expectedProfileRef + "@" + stage.profileVersion();
        String expectedGeometryPlanRef = creativeRequiredResultText(
                stageBinding.get("sourceGeometryPlanRef"), "sourceGeometryPlanRef");
        requireCreativeText(Objects.equals(export.get("outputArtifactVersionRef"), exactOutputRef)
                        && Objects.equals(export.get("sourceArtifactRef"), expectedSourceArtifactRef)
                        && Objects.equals(export.get("sourceArtifactVersionRef"), expectedSourceVersionRef)
                        && Objects.equals(export.get("targetFormatProfileRef"), expectedProfileRef)
                        && Objects.equals(export.get("targetFormatProfileVersionRef"), expectedProfileVersionRef)
                        && Objects.equals(export.get("sourceGeometryPlanRef"), expectedGeometryPlanRef)
                        && export.get("outputRegistrationResultRef") instanceof String resultRef && !resultRef.isBlank()
                        && export.get("outputRegistrationReceiptRef") instanceof String receiptRef && !receiptRef.isBlank(),
                "spatial-export result must bind its exact profile, plan, output and registration references");
        Set<String> allowedExportFields = new java.util.HashSet<>(Set.of(
                "sourceArtifactRef", "sourceArtifactVersionRef", "targetFormatProfileRef",
                "targetFormatProfileVersionRef", "sourceGeometryPlanRef", "outputArtifactVersionRef",
                "outputRegistrationResultRef", "outputRegistrationReceiptRef", "conversionReport"));
        allowedExportFields.add("sceneVersionRef");
        allowedExportFields.add("rigVersionRef");
        requireCreativeText(allowedExportFields.containsAll(export.keySet()),
                "spatial-export P1 payload contains an undeclared field");
        String expectedRigVersionRef = stage.inputs().stream().filter(input -> !input.artifactId().isBlank())
                .map(input -> input.artifactId() + "@" + input.versionId()).findFirst().orElse("");
        if (export.containsKey("rigVersionRef")) {
            requireCreativeText(Objects.equals(export.get("rigVersionRef"), expectedRigVersionRef),
                    "spatial-export rigVersionRef must match its exact accepted rig source");
        }
        if (export.containsKey("sceneVersionRef")) {
            CreativeOutputVersionRef scene = priorOutputs.get("scene");
            requireCreativeText(scene != null
                            && Objects.equals(export.get("sceneVersionRef"), scene.artifactId() + "@" + scene.versionId()),
                    "spatial-export sceneVersionRef must match the exact registered scene stage result");
        }
        Map<?, ?> conversion = creativeResultMap(export.get("conversionReport"), "spatial-export conversion report");
        requireCreativeText(conversion.keySet().equals(Set.of(
                        "sourceArtifactRef", "sourceArtifactVersionRef", "targetFormatProfileRef",
                        "targetFormatProfileVersionRef", "sourceGeometryPlanRef", "coordinateTransformRef",
                        "unitTransformRef", "axisTransformRef", "handednessDisposition", "originDisposition",
                        "fieldDispositionRecords", "unsupportedFieldDisposition", "integrityEvidenceRef")),
                "spatial-export conversion report cannot contain undeclared fields");
        requireCreativeText(Objects.equals(conversion.get("sourceArtifactRef"), expectedSourceArtifactRef)
                        && Objects.equals(conversion.get("sourceArtifactVersionRef"), expectedSourceVersionRef)
                        && Objects.equals(conversion.get("targetFormatProfileRef"), expectedProfileRef)
                        && Objects.equals(conversion.get("targetFormatProfileVersionRef"), expectedProfileVersionRef)
                        && Objects.equals(conversion.get("sourceGeometryPlanRef"), expectedGeometryPlanRef),
                "spatial-export conversion report must retain the exact source/profile/plan tuple");
        for (String field : List.of("coordinateTransformRef", "unitTransformRef", "axisTransformRef",
                "handednessDisposition", "originDisposition", "fieldDispositionRecords",
                "unsupportedFieldDisposition", "integrityEvidenceRef")) {
            requireCreativeText(conversion.containsKey(field), "spatial-export conversion report is missing " + field);
        }
        for (String field : List.of("coordinateTransformRef", "unitTransformRef", "axisTransformRef",
                "integrityEvidenceRef")) {
            creativeRequiredResultText(conversion.get(field), "conversionReport." + field);
        }
        requireCreativeText(Set.of("PRESERVED", "TRANSFORMED", "REJECTED").contains(conversion.get("handednessDisposition"))
                        && Set.of("PRESERVED", "TRANSFORMED", "REJECTED").contains(conversion.get("originDisposition"))
                        && Set.of("NONE", "ALL_EXPLICITLY_DISPOSITIONED", "REJECTED")
                                .contains(conversion.get("unsupportedFieldDisposition"))
                        && conversion.get("fieldDispositionRecords") instanceof List<?> fields && !fields.isEmpty(),
                "spatial-export conversion report dispositions must be explicit and complete");
        List<?> fields = (List<?>) conversion.get("fieldDispositionRecords");
        for (Object fieldValue : fields) {
            Map<?, ?> field = creativeResultMap(fieldValue, "field disposition record");
            requireCreativeText(field.keySet().equals(Set.of("sourceFieldRef", "disposition", "reason", "evidenceRef"))
                            && field.get("sourceFieldRef") instanceof String sourceField && !sourceField.isBlank()
                            && Set.of("PRESERVED", "TRANSFORMED", "OMITTED_WITH_EXPLICIT_LOSS", "REJECTED")
                                    .contains(field.get("disposition"))
                            && field.get("reason") instanceof String reason && !reason.isBlank()
                            && field.get("evidenceRef") instanceof String evidence && !evidence.isBlank(),
                    "spatial-export field disposition must give one evidence-backed disposition per field");
        }
        CreativeOutputRegistrationReceipt registrationReceipt = stageResult.outputRegistrationReceipt();
        requireCreativeText(registrationReceipt != null
                        && Objects.equals(registrationReceipt.resultRef(), export.get("outputRegistrationResultRef")),
                "spatial-export must resolve its separate output-registration result reference");
        validateOutputRegistrationResult(exact, expectedSourceVersionRef,
                creativeResultMap(registrationReceipt.operationResult(), "output registration result"),
                creativeRequiredResultText(export.get("outputRegistrationReceiptRef"),
                        "outputRegistrationReceiptRef"));
    }

    private static void validateOutputRegistrationResult(
            CreativeOutputVersionRef exact,
            String expectedSourceVersionRef,
            Map<?, ?> registration,
            String expectedReceiptRef) {
        requireCreativeText("SUCCEEDED".equals(registration.get("outcome"))
                        && "media.operation.artifact.output.register.v1".equals(registration.get("operationRef"))
                        && creativeResultLong(registration.get("operationVersion"), "operationVersion") == 1L
                        && registration.get("requestId") instanceof String requestId && !requestId.isBlank()
                        && creativeDateTime(registration.get("observedAt"), "output-registration observedAt"),
                "separate output-registration result must be the exact successful owner operation");
        requireCreativeText(registration.keySet().equals(Set.of(
                        "outcome", "operationRef", "operationVersion", "requestId", "observedAt", "outputs", "provenance")),
                "output-registration P1 result cannot contain undeclared fields");
        List<?> outputs = creativeResultList(registration.get("outputs"), "output-registration outputs");
        requireCreativeText(outputs.size() == 1, "output-registration must return one governed artifact reference");
        Map<?, ?> registered = creativeResultMap(outputs.getFirst(), "registered output");
        requireCreativeText(registered.keySet().equals(Set.of("artifactType", "payload"))
                        && Objects.equals(registered.get("artifactType"),
                                "governed-artifact-reference-or-lifecycle-observation"),
                "output-registration result must use its declared governed-artifact-reference output type");
        Map<?, ?> payload = creativeResultMap(registered.get("payload"), "registered artifact payload");
        requireCreativeText(payload.keySet().equals(Set.of("kind", "artifactId", "versionId",
                                "registrationReceiptRef", "contentDigest", "registeredAt"))
                        && Objects.equals(payload.get("kind"), "governed-artifact-reference")
                        && Objects.equals(payload.get("artifactId"), exact.artifactId())
                        && Objects.equals(payload.get("versionId"), exact.versionId())
                        && Objects.equals(payload.get("registrationReceiptRef"), expectedReceiptRef)
                        && Objects.equals(payload.get("contentDigest"), exact.sha256())
                        && creativeDateTime(payload.get("registeredAt"), "output-registration registeredAt"),
                "output-registration payload must resolve the exact output version and receipt");
        Map<?, ?> provenance = creativeResultMap(registration.get("provenance"), "output-registration provenance");
        Set<String> allowedProvenanceFields = Set.of(
                "sourceRefs", "policyDecisionRef", "outputDigest", "originBindingRef");
        requireCreativeText(allowedProvenanceFields.containsAll(provenance.keySet())
                        && provenance.get("sourceRefs") instanceof List<?> sourceRefs
                        && !sourceRefs.isEmpty() && sourceRefs.contains(expectedSourceVersionRef)
                        && provenance.get("policyDecisionRef") instanceof String policyRef && !policyRef.isBlank()
                        && Objects.equals(provenance.get("outputDigest"), exact.sha256()),
                "output-registration provenance must bind its exact sources, policy and output digest");
        if (provenance.containsKey("originBindingRef")) {
            requireCreativeText(provenance.get("originBindingRef") instanceof String origin && !origin.isBlank(),
                    "output-registration origin binding reference must be nonempty");
        }
    }

    private static String creativeRequiredResultText(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(field + " is required in the accepted creative binding");
        }
        return text;
    }

    private static boolean creativeDateTime(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) return false;
        try {
            Instant.parse(text);
            return true;
        } catch (java.time.format.DateTimeParseException malformed) {
            throw new IllegalArgumentException(field + " must be a date-time", malformed);
        }
    }

    private static List<String> creativeStageSourceRefs(
            MediaRuntimeContracts.CreativeOperationStageSnapshot stage,
            Map<String, CreativeOutputVersionRef> priorOutputs) {
        List<String> refs = new ArrayList<>();
        for (var input : stage.inputs()) {
            if (!input.sourceOutputSlotRef().isBlank()) {
                CreativeOutputVersionRef prior = priorOutputs.get(input.sourceOutputSlotRef());
                if (prior == null) throw new IllegalArgumentException("creative result is missing an exact prior-stage source");
                refs.add(prior.artifactId() + "@" + prior.versionId());
            } else {
                refs.add(input.artifactId() + "@" + input.versionId());
            }
        }
        return List.copyOf(refs);
    }

    private static Map<?, ?> creativeResultMap(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(field + " must be an object");
        return map;
    }

    private static List<?> creativeResultList(Object value, String field) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException(field + " must be an array");
        return list;
    }

    private static List<String> creativeResultStrings(Object value, String field) {
        List<?> raw = creativeResultList(value, field);
        List<String> strings = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException(field + " must contain nonempty strings");
            }
            strings.add(text);
        }
        return List.copyOf(strings);
    }

    private static long creativeResultLong(Object value, String field) {
        if (!(value instanceof Number number) || number.doubleValue() != number.longValue()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return number.longValue();
    }

    private static void requireCreativeText(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    /**
     * Reads a canonical job by its idempotent request identity under the authenticated
     * tenant/principal. Request ids never grant access to another principal's job.
     */
    @Override
    public Optional<ProcessingJob> jobByRequestId(
            String requestId, MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (authenticated == null || requestId == null || requestId.isBlank()) return Optional.empty();
        ensureOpen();
        String tenantId = authenticated.tenantId();
        String principalId = authenticated.principalId();
        Optional<ProcessingJob> canonicalRender = jobStore.findCanonicalRenderByRequest(
                tenantId, principalId, requestId)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.principalId().equals(principalId)
                        && value.requestId().equals(requestId));
        Optional<ProcessingJob> legacy = jobStore.findByRequest(tenantId, requestId)
                .filter(value -> value.tenantId().equals(tenantId)
                        && value.principalId().equals(principalId)
                        && value.requestId().equals(requestId)
                        && !isCanonicalSubmitRenderJob(value));
        // Request-only lookup cannot disambiguate a historical tenant/request identity from a
        // canonical submit-render tenant/principal/request identity when both were legitimately
        // retained. The job-id route remains exact and available for either job.
        if (canonicalRender.isPresent() && legacy.isPresent()) return Optional.empty();
        Optional<ProcessingJob> owned = canonicalRender.isPresent() ? canonicalRender : legacy;
        owned.ifPresent(this::requireWorkloadDelegationForDisclosure);
        return owned;
    }

    private static boolean isCanonicalSubmitRenderJob(ProcessingJob job) {
        return job != null
                && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                && Long.valueOf(1L).equals(job.canonicalTargetOperationVersion());
    }

    /** @deprecated A tenant-scoped list is insufficient where jobs belong to principals. */
    @Deprecated
    public List<ProcessingJob> jobs(String tenantId, int limit) {
        throw new SecurityException("Authenticated principal is required to list Media jobs");
    }

    public List<ProcessingJob> jobs(String tenantId, String principalId, int limit) {
        ensureOpen();
        requirePrincipal(principalId);
        return jobStore.list(tenantId, Math.max(1, Math.min(limit, 1_000))).stream()
                .filter(value -> value.principalId().equals(principalId))
                .map(value -> workloadDelegation == null ? value : withResultAtSameRevision(value, Map.of()))
                .toList();
    }

    /**
     * Read-observation of one job carrying both the durable status and the projected PDP-1
     * logical status. Facts beyond the stored job and latest attempt are only claimed when they
     * are durably observable at read time; states such as RECONCILING are therefore only
     * projected when this runtime is itself performing the reconciliation pass.
     */
    public Optional<MediaJobView> jobView(String tenantId, String principalId, String jobId) {
        return job(tenantId, principalId, jobId).map(this::projectJobView);
    }

    public List<MediaJobView> jobViews(String tenantId, String principalId, int limit) {
        return jobs(tenantId, principalId, limit).stream().map(this::projectJobView).toList();
    }

    /** Returns one host-scoped, bounded job-list observation from the owning store snapshot. */
    public JobListSnapshot jobListSnapshot(String tenantId, String principalId, int limit) {
        ensureOpen();
        requirePrincipal(principalId);
        if (tenantId == null || tenantId.isBlank()) throw new IllegalArgumentException("tenantId is required");
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        JobListSnapshot snapshot = jobStore.listSnapshot(tenantId, principalId, limit);
        if (snapshot == null || !snapshot.observed() || snapshot.jobs().size() > limit
                || snapshot.jobs().stream().anyMatch(job -> !tenantId.equals(job.tenantId())
                        || !principalId.equals(job.principalId()))) {
            return JobListSnapshot.unknown();
        }
        if (workloadDelegation == null) return snapshot;
        return new JobListSnapshot(snapshot.jobs().stream()
                .map(value -> withResultAtSameRevision(value, Map.of())).toList(),
                snapshot.readVersion(), snapshot.observedAt());
    }

    /** Projects only from the row in the list snapshot. */
    public MediaJobView projectJobListView(ProcessingJob job) {
        return projectJobView(workloadDelegation == null ? job : withResultAtSameRevision(job, Map.of()));
    }

    /**
     * Projects the logical status for a stored job. The local runtime persists no job retry
     * budget or partial-output disposition and performs reconciliation in bounded startup
     * passes, so a steady-state read supplies no such evidence — OUTCOME_UNKNOWN is reported
     * verbatim rather than optimistically re-labeled.
     */
    public MediaJobView projectJobView(ProcessingJob job) {
        return withholdUnvalidatedRenderResult(MediaJobView.of(job, MediaLifecycleProjection.projectJob(
                job, null, MediaLifecycleProjection.JobFacts.none())));
    }

    /** Generic job projections cannot disclose recorder output without live current-rights readback. */
    private static MediaJobView withholdUnvalidatedRenderResult(MediaJobView view) {
        if (view.jobType() != JobType.RENDER) return view;
        return new MediaJobView(
                view.jobId(), view.requestId(), view.tenantId(), view.principalId(), view.artifactId(),
                view.jobType(), view.providerId(), view.status(), view.logicalStatus(), view.createdAt(),
                view.startedAt(), view.completedAt(), Map.of(), view.failureCode(), view.version(),
                view.expectedArtifactVersion(), view.requestFingerprint());
    }

    public enum RecorderRenderReadbackDisposition {
        PUBLISHED, OUTPUT_REGISTRATION_UNVERIFIED, UNKNOWN, NOT_TERMINAL
    }

    /**
     * Resolves the immutable producing project revision for an exact recorder output. Absence leaves lineage
     * unknown. The registered artifact's metadata only locates the job and supplies candidate identifiers.
     */
    Optional<MediaCanonicalJobSubmitRequest.ProjectRevisionRef> readRecorderOutputProducingRevision(
            MediaArtifactVersionReference output, AuthenticatedPrincipal authenticated) {
        if (output == null || authenticated == null) return Optional.empty();
        try {
            String tenantId = authenticated.tenantId();
            MediaArtifact artifact = artifact(tenantId, authenticated.principalId(), output).orElse(null);
            if (artifact == null || !tenantId.equals(artifact.tenantId()) || !artifact.expiresAt().isAfter(clock.instant())
                    || !RECORDER_OUTPUT_SCHEMA.equals(artifact.metadata().get("renderSchema"))
                    || !(artifact.metadata().get("jobId") instanceof String jobId)) return Optional.empty();
            RecorderRenderResult result = readRecorderRenderResult(jobId, authenticated).result().orElse(null);
            if (result == null || !output.equals(result.artifactVersionRef())
                    || !artifact.sha256().equals(result.contentDigest())) return Optional.empty();
            RenderSubmissionSnapshot accepted = jobStore.findRenderSubmissionSnapshot(tenantId, jobId).orElse(null);
            if (accepted == null || !accepted.requestId().equals(result.requestId())
                    || !accepted.requestFingerprint().equals(result.requestFingerprint())
                    || !tenantId.equals(accepted.resolvedPlan().tenantId())
                    || !accepted.resolvedPlan().equals(result.resolvedPlanVersionRef())
                    || !accepted.outputSlotId().equals(result.expectedOutputSlotRef())) return Optional.empty();
            var source = accepted.sourceSnapshot();
            if (!source.projectBacked() || !source.snapshotId().equals(result.sourceSnapshotId())
                    || !source.snapshotDigest().equals(result.sourceSnapshotDigest())
                    || !source.artifactVersionRefs().equals(result.exactSourceVersionRefs())
                    || !(artifact.metadata().get("projectId") instanceof String projectId) || projectId.isBlank()
                    || !(artifact.metadata().get("revisionId") instanceof String revisionId) || revisionId.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> revision = Map.of("objectType", "media.domain.project-revision",
                    "identity", Map.of("tenantId", tenantId, "projectId", projectId, "revisionId", revisionId));
            if (!source.projectRevisionRef().equals(MediaJobRequestFingerprint.canonicalJson(revision))) {
                return Optional.empty();
            }
            String digest = "sha256:" + hash(MediaJobRequestFingerprint.canonicalJson(Map.of(
                    "snapshotId", source.snapshotId(),
                    "artifactVersionRefs", source.artifactVersionRefs().stream()
                            .map(RenderSourceArtifactVersionRef::toJsonValue).toList(),
                    "projectBacked", true,
                    "projectRevisionRef", revision)));
            if (!source.snapshotDigest().equals(digest)) return Optional.empty();
            return Optional.of(new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(tenantId, projectId, revisionId));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** Internal owner-verified readback outcome; this is not an HTTP response envelope. */
    public record RecorderRenderReadback(
            RecorderRenderReadbackDisposition disposition,
            Optional<RecorderRenderResult> result,
            Instant observedAt,
            Optional<ProcessingJob> currentJob) {
        public RecorderRenderReadback {
            disposition = java.util.Objects.requireNonNull(disposition, "disposition");
            result = java.util.Objects.requireNonNull(result, "result");
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
            currentJob = java.util.Objects.requireNonNull(currentJob, "currentJob");
            if ((disposition == RecorderRenderReadbackDisposition.PUBLISHED) != result.isPresent()) {
                throw new IllegalArgumentException("PUBLISHED requires one verified recorder result only");
            }
        }
    }

    /**
     * Reads one completed recorder result under the authenticated tenant and principal. The job store proves the
     * exact terminal result, attempt/output fence and artifact registration; each persisted source-rights decision
     * is then revalidated by its issuing owner before the typed result can be returned.
     */
    public RecorderRenderReadback readRecorderRenderResult(String jobId, AuthenticatedPrincipal authenticated) {
        if (authenticated == null || jobId == null || jobId.isBlank()) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        try {
            ensureOpen();
        } catch (RuntimeException unavailable) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }

        final ProcessingJob job;
        try {
            job = jobStore.find(authenticated.tenantId(), jobId).orElse(null);
        } catch (RuntimeException unavailable) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        if (job == null || !authenticated.tenantId().equals(job.tenantId())
                || !authenticated.principalId().equals(job.principalId()) || job.jobType() != JobType.RENDER) {
            return recorderRenderReadback(
                    RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED, Optional.empty());
        }
        if (job.status() != JobStatus.COMPLETED || job.completedAt() == null) {
            return recorderRenderReadback(
                    RecorderRenderReadbackDisposition.NOT_TERMINAL, Optional.empty(), Optional.of(job));
        }
        if (workloadDelegation != null) {
            try {
                requireCurrentWorkloadDelegation(job, 1);
            } catch (WorkloadDelegationDeniedException | WorkloadDelegationConflictException denied) {
                return recorderRenderReadback(
                        RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                        Optional.empty(), Optional.of(job));
            } catch (RuntimeException unavailable) {
                return recorderRenderReadback(
                        RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
            }
        }

        final Optional<RecorderRenderResult> storedResult;
        try {
            storedResult = jobStore.findRecorderRenderResult(authenticated.tenantId(), job.jobId());
        } catch (RuntimeException unavailable) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        if (storedResult == null) {
            return recorderRenderReadback(
                    RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }
        if (storedResult.isEmpty() || !recorderResultMatchesJob(job, storedResult.get())) {
            return recorderRenderReadback(
                    RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), Optional.of(job));
        }

        if (sourceAuthorizationAuthority == null) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        try {
            if (!sourceAuthorizationAuthority.ready()
                    || config.productionLike() && !sourceAuthorizationAuthority.productionEligible()
                    || config.productionLike() && !authenticated.idpVerified()) {
                return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
            }
        } catch (RuntimeException unavailable) {
            return recorderRenderReadback(RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }

        RecorderRenderResult result = storedResult.get();
        List<SourceRightsDecisionRef> references = result.sourceRightsDecisionRefs();
        List<Evidence> revalidated = new ArrayList<>(references.size());
        boolean deniedOrMismatched = false;
        boolean unavailable = false;
        // Revalidate every persisted source-rights decision first, then timestamp the complete read observation.
        // The returned observation time must not predate any currentness check used to disclose the result.
        for (SourceRightsDecisionRef reference : references) {
            final MediaSourceAuthorizationContracts.Decision decision;
            try {
                decision = sourceAuthorizationAuthority.revalidatePersistedDecision(reference, authenticated);
            } catch (RuntimeException failure) {
                unavailable = true;
                continue;
            }
            if (decision == null) {
                unavailable = true;
                continue;
            }
            if (decision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                unavailable = true;
                continue;
            }
            if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || decision.evidence() == null) {
                deniedOrMismatched = true;
                continue;
            }
            revalidated.add(decision.evidence());
        }

        Instant observedAt = clock.instant();
        if (unavailable) {
            return new RecorderRenderReadback(
                    RecorderRenderReadbackDisposition.UNKNOWN, Optional.empty(), observedAt, Optional.of(job));
        }
        if (deniedOrMismatched || revalidated.size() != references.size()) {
            return new RecorderRenderReadback(
                    RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), observedAt, Optional.of(job));
        }
        for (int index = 0; index < references.size(); index++) {
            if (!persistedDecisionMatches(
                    references.get(index), revalidated.get(index), authenticated, observedAt)) {
                return new RecorderRenderReadback(
                        RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                        Optional.empty(), observedAt, Optional.of(job));
            }
        }
        return new RecorderRenderReadback(
                RecorderRenderReadbackDisposition.PUBLISHED, Optional.of(result), observedAt, Optional.of(job));
    }

    public enum J18MultitrackRenderReadbackDisposition {
        PUBLISHED, OUTPUT_REGISTRATION_UNVERIFIED, UNKNOWN, NOT_TERMINAL, NOT_APPLICABLE
    }

    /** Internal owner-verified readback for the J18 sibling result projection. */
    public record J18MultitrackRenderReadback(
            J18MultitrackRenderReadbackDisposition disposition,
            Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> result,
            Instant observedAt,
            Optional<ProcessingJob> currentJob) {
        public J18MultitrackRenderReadback {
            disposition = java.util.Objects.requireNonNull(disposition, "disposition");
            result = java.util.Objects.requireNonNull(result, "result");
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
            currentJob = java.util.Objects.requireNonNull(currentJob, "currentJob");
            if ((disposition == J18MultitrackRenderReadbackDisposition.PUBLISHED) != result.isPresent()) {
                throw new IllegalArgumentException("PUBLISHED requires one verified J18 result only");
            }
        }
    }

    /**
     * Reads the J18 result under the authenticated tenant/principal after the job store proves exact terminal
     * attempt/output joins. Every persisted source-rights decision is then revalidated before disclosure.
     */
    public J18MultitrackRenderReadback readJ18MultitrackRenderResult(
            String jobId, AuthenticatedPrincipal authenticated) {
        if (authenticated == null || jobId == null || jobId.isBlank()) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        try {
            ensureOpen();
        } catch (RuntimeException unavailable) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }

        final ProcessingJob job;
        try {
            job = jobStore.find(authenticated.tenantId(), jobId).orElse(null);
        } catch (RuntimeException unavailable) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty());
        }
        if (job == null || !authenticated.tenantId().equals(job.tenantId())
                || !authenticated.principalId().equals(job.principalId()) || job.jobType() != JobType.RENDER) {
            return j18RenderReadback(
                    J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), Optional.ofNullable(job));
        }
        if (job.status() != JobStatus.COMPLETED || job.completedAt() == null) {
            return j18RenderReadback(
                    J18MultitrackRenderReadbackDisposition.NOT_TERMINAL, Optional.empty(), Optional.of(job));
        }
        if (!RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())) {
            return j18RenderReadback(
                    J18MultitrackRenderReadbackDisposition.NOT_APPLICABLE, Optional.empty(), Optional.of(job));
        }

        final RenderSubmissionSnapshot snapshot;
        try {
            snapshot = jobStore.findRenderSubmissionSnapshot(authenticated.tenantId(), job.jobId()).orElse(null);
        } catch (RuntimeException unavailable) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }
        if (snapshot == null) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }
        try {
            if (!isJ18MultitrackProfile(snapshot)) {
                return j18RenderReadback(
                        J18MultitrackRenderReadbackDisposition.NOT_APPLICABLE,
                        Optional.empty(), Optional.of(job));
            }
            MediaJ18RenderContracts.validateAcceptedSnapshot(job, snapshot);
        } catch (RuntimeException invalidSnapshot) {
            return j18RenderReadback(
                    J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), Optional.of(job));
        }

        if (workloadDelegation != null) {
            try {
                requireCurrentWorkloadDelegation(job, 1);
            } catch (WorkloadDelegationDeniedException | WorkloadDelegationConflictException denied) {
                return j18RenderReadback(
                        J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                        Optional.empty(), Optional.of(job));
            } catch (RuntimeException unavailable) {
                return j18RenderReadback(
                        J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
            }
        }

        final Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> storedResult;
        try {
            storedResult = jobStore.findJ18MultitrackRenderResult(authenticated.tenantId(), job.jobId());
        } catch (RuntimeException unavailable) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }
        if (storedResult == null || storedResult.isEmpty()
                || !j18ResultMatchesAcceptedSnapshot(job, snapshot, storedResult.orElseThrow())) {
            return j18RenderReadback(
                    J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), Optional.of(job));
        }

        if (sourceAuthorizationAuthority == null) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }
        try {
            if (!sourceAuthorizationAuthority.ready()
                    || config.productionLike() && !sourceAuthorizationAuthority.productionEligible()
                    || config.productionLike() && !authenticated.idpVerified()) {
                return j18RenderReadback(
                        J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
            }
        } catch (RuntimeException unavailable) {
            return j18RenderReadback(J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), Optional.of(job));
        }

        MediaJ18RenderContracts.J18MultitrackRenderResult result = storedResult.orElseThrow();
        List<SourceRightsDecisionRef> references = result.sourceRightsDecisionRefs();
        List<Evidence> revalidated = new ArrayList<>(references.size());
        boolean deniedOrMismatched = false;
        boolean unavailable = false;
        for (SourceRightsDecisionRef reference : references) {
            final MediaSourceAuthorizationContracts.Decision decision;
            try {
                decision = sourceAuthorizationAuthority.revalidatePersistedDecision(reference, authenticated);
            } catch (RuntimeException failure) {
                unavailable = true;
                continue;
            }
            if (decision == null || decision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                unavailable = true;
                continue;
            }
            if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED || decision.evidence() == null) {
                deniedOrMismatched = true;
                continue;
            }
            revalidated.add(decision.evidence());
        }

        Instant observedAt = clock.instant();
        if (unavailable) {
            return new J18MultitrackRenderReadback(
                    J18MultitrackRenderReadbackDisposition.UNKNOWN, Optional.empty(), observedAt, Optional.of(job));
        }
        if (deniedOrMismatched || revalidated.size() != references.size()) {
            return new J18MultitrackRenderReadback(
                    J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                    Optional.empty(), observedAt, Optional.of(job));
        }
        for (int index = 0; index < references.size(); index++) {
            if (!persistedDecisionMatches(references.get(index), revalidated.get(index), authenticated, observedAt)) {
                return new J18MultitrackRenderReadback(
                        J18MultitrackRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED,
                        Optional.empty(), observedAt, Optional.of(job));
            }
        }
        return new J18MultitrackRenderReadback(
                J18MultitrackRenderReadbackDisposition.PUBLISHED, Optional.of(result), observedAt, Optional.of(job));
    }

    private J18MultitrackRenderReadback j18RenderReadback(
            J18MultitrackRenderReadbackDisposition disposition, Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> result) {
        return new J18MultitrackRenderReadback(disposition, result, clock.instant(), Optional.empty());
    }

    private J18MultitrackRenderReadback j18RenderReadback(
            J18MultitrackRenderReadbackDisposition disposition,
            Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> result,
            Optional<ProcessingJob> currentJob) {
        return new J18MultitrackRenderReadback(disposition, result, clock.instant(), currentJob);
    }

    private RecorderRenderReadback recorderRenderReadback(
            RecorderRenderReadbackDisposition disposition, Optional<RecorderRenderResult> result) {
        return new RecorderRenderReadback(disposition, result, clock.instant(), Optional.empty());
    }

    private RecorderRenderReadback recorderRenderReadback(
            RecorderRenderReadbackDisposition disposition,
            Optional<RecorderRenderResult> result,
            Optional<ProcessingJob> currentJob) {
        return new RecorderRenderReadback(disposition, result, clock.instant(), currentJob);
    }

    private static boolean recorderResultMatchesJob(ProcessingJob job, RecorderRenderResult result) {
        if (!RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                || !job.requestId().equals(result.requestId())
                || !job.requestFingerprint().equals(result.requestFingerprint())
                || !job.jobId().equals(result.logicalJobId())
                || !job.tenantId().equals(result.jobRevisionRef().tenantId())
                || !job.jobId().equals(result.jobRevisionRef().jobId())
                || job.version() != result.jobRevisionRef().revision()
                || !job.tenantId().equals(result.resultAuthorityRef().tenantId())
                || !job.jobId().equals(result.resultAuthorityRef().jobId())
                || job.version() != result.resultAuthorityRef().revision()
                || result.registrationReceiptRef().attemptNumber()
                        != result.resultAuthorityRef().attemptNumber()
                || !job.tenantId().equals(result.registrationReceiptRef().tenantId())
                || !job.jobId().equals(result.registrationReceiptRef().jobId())
                || !result.artifactVersionRef().equals(result.registrationReceiptRef().artifactVersionRef())) {
            return false;
        }
        List<com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef> sources =
                result.exactSourceVersionRefs();
        List<SourceRightsDecisionRef> rights = result.sourceRightsDecisionRefs();
        if (sources.isEmpty() || sources.size() != rights.size()) return false;
        for (int index = 0; index < sources.size(); index++) {
            if (!job.tenantId().equals(sources.get(index).tenantId())
                    || !sources.get(index).equals(rights.get(index).exactSourceArtifactVersionRef())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isJ18MultitrackProfile(RenderSubmissionSnapshot snapshot) {
        return snapshot != null && MediaJ18RenderContracts.isMultitrackProfile(snapshot.renderProfile().profileRef());
    }

    private static boolean j18ResultMatchesAcceptedSnapshot(
            ProcessingJob job,
            RenderSubmissionSnapshot snapshot,
            MediaJ18RenderContracts.J18MultitrackRenderResult result) {
        try {
            MediaJ18RenderContracts.validateAcceptedSnapshot(job, snapshot);
            if (job.status() != JobStatus.COMPLETED || job.completedAt() == null
                    || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                    || !job.requestId().equals(result.requestId())
                    || !job.requestFingerprint().equals(result.requestFingerprint())
                    || !job.jobId().equals(result.logicalJobId())
                    || !job.tenantId().equals(result.jobRevisionRef().tenantId())
                    || !job.jobId().equals(result.jobRevisionRef().jobId())
                    || job.version() != result.jobRevisionRef().revision()
                    || !job.tenantId().equals(result.resultAuthorityRef().tenantId())
                    || !job.jobId().equals(result.resultAuthorityRef().jobId())
                    || job.version() != result.resultAuthorityRef().revision()
                    || result.registrationReceiptRef().attemptNumber()
                            != result.resultAuthorityRef().attemptNumber()
                    || !job.tenantId().equals(result.registrationReceiptRef().tenantId())
                    || !job.jobId().equals(result.registrationReceiptRef().jobId())
                    || !result.artifactVersionRef().equals(result.registrationReceiptRef().artifactVersionRef())
                    || !result.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                    || !result.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                    || !result.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                    || !result.projectRevisionRef().equals(MediaJ18RenderContracts.projectRevisionFromSnapshot(snapshot))
                    || !result.timelineRef().equals(MediaJ18RenderContracts.timelineFromSnapshot(snapshot))
                    || !result.resolvedPlanRef().equals(new MediaRecorderRenderContracts.PlanIdentityRef(
                            snapshot.resolvedPlan().tenantId(), snapshot.resolvedPlan().planId()))
                    || !result.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                    || !result.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                    || !result.renderProfileVersionRef().equals(snapshot.renderProfile())
                    || !result.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || !result.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                    || !result.sourceRightsDecisionRefs().equals(decodeSourceRightsDecisionRefs(snapshot))) {
                return false;
            }
            List<com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact> required =
                    snapshot.requiredCompanionArtifacts();
            List<MediaJ18RenderContracts.J18CompanionArtifact> actual = result.companionArtifacts();
            if (required.size() != actual.size()) return false;
            for (int index = 0; index < required.size(); index++) {
                var expected = required.get(index);
                var verified = actual.get(index).verifiedCompanion();
                if (expected.kind() != verified.kind()
                        || !expected.expectedOutputSlotRef().equals(verified.expectedOutputSlotRef())
                        || !expected.exactOrderedCaptionSourceVersionRefs()
                                .equals(verified.exactOrderedCaptionSourceVersionRefs())
                        || !expected.timingBinding().equals(verified.timingBinding())) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean persistedDecisionMatches(
            SourceRightsDecisionRef reference,
            Evidence evidence,
            AuthenticatedPrincipal authenticated,
            Instant observedAt) {
        var source = reference.exactSourceArtifactVersionRef();
        return reference.currentAt(observedAt)
                && evidence.authorityId().equals(reference.authorityId())
                && evidence.decisionId().equals(reference.decisionId())
                && evidence.tenantId().equals(authenticated.tenantId())
                && evidence.principalId().equals(authenticated.principalId())
                && evidence.tenantId().equals(source.tenantId())
                && evidence.artifactId().equals(source.artifactId())
                && evidence.sourceVersionId().equals(source.versionId())
                && evidence.operation().equals(RenderSubmissionSnapshot.OPERATION_REF)
                && evidence.purpose().equals(reference.purpose())
                && evidence.revocationEpoch() == reference.revocationEpoch()
                && evidence.verifiedAt().equals(reference.verifiedAt())
                && evidence.expiresAt().equals(reference.expiresAt())
                && !evidence.verifiedAt().isAfter(observedAt)
                && evidence.expiresAt().isAfter(observedAt);
    }

    public enum JobCancellationState { CANCEL_REQUESTED, ALREADY_TERMINAL, UNKNOWN_OUTCOME }

    /** Durable cancellation request observation. CANCEL_REQUESTED is not job finality. */
    public record JobCancellationResponse(
            String operationRef,
            String requestId,
            String cancellationRequestId,
            JobCancellationState state,
            boolean replayed,
            Instant observedAt,
            String jobId,
            String currentJobState,
            List<String> currentAttemptStates,
            String reconcilePath,
            boolean automaticRetryAllowed,
            MediaJobView job) { }

    public static final class JobCancellationRequestConflictException extends IllegalStateException {
        public JobCancellationRequestConflictException() {
            super("a different cancellation request already owns this job");
        }
    }

    public static final class JobCancellationVersionConflictException extends IllegalStateException {
        private final long expected;
        private final long actual;

        public JobCancellationVersionConflictException(long expected, long actual) {
            super("Media job version changed before cancellation was reserved");
            this.expected = expected;
            this.actual = actual;
        }

        public long expected() { return expected; }
        public long actual() { return actual; }
    }

    public static final class JobCancellationNotFoundException extends IllegalArgumentException {
        public JobCancellationNotFoundException() {
            super("Media job is not available in this tenant and principal scope");
        }
    }

    /**
     * Persists one request before asking a provider to stop. The job remains in its current state;
     * only the worker/reconciler may establish terminal cancellation finality.
     */
    public JobCancellationResponse requestJobCancellation(
            String tenantId, String principalId, String jobId, String requestId,
            long expectedJobVersion, String reason) {
        return requestJobCancellation(tenantId, principalId, jobId, requestId,
                expectedJobVersion, reason, null);
    }

    private JobCancellationResponse requestJobCancellation(
            String tenantId, String principalId, String jobId, String requestId,
            long expectedJobVersion, String reason, ParentCancellationContext parentCause) {
        ensureOpen();
        requirePrincipal(principalId);
        requireCanonicalCancellationId(requestId);
        if (expectedJobVersion < 1) throw new IllegalArgumentException("expectedJobVersion must be positive");
        String normalizedReason = cancellationReason(reason);
        if (parentCause != null && (!tenantId.equals(parentCause.tenantId())
                || !normalizedReason.equals(parentCause.reason()))) {
            throw new IllegalArgumentException("child cancellation must retain its persisted parent cause");
        }
        ProcessingJob current = findOwnedJobForCancellation(tenantId, principalId, jobId);
        String fingerprint = jobCancellationFingerprint(
                tenantId, principalId, jobId, requestId, expectedJobVersion, normalizedReason, parentCause);

        Map<String, Object> prior = canonicalCancellationRequest(current.result());
        if (prior != null && requestId.equals(prior.get("requestId"))) {
            if (!fingerprint.equals(prior.get("requestFingerprint"))) {
                throw new JobCancellationRequestConflictException();
            }
            current = resumeTranscodeCancellation(current);
            JobCancellationState state = cancellationTerminal(current.status())
                    ? JobCancellationState.ALREADY_TERMINAL
                    : "UNKNOWN".equals(prior.get("providerOutcome"))
                    || "DISPATCH_STARTED".equals(prior.get("providerOutcome"))
                    ? JobCancellationState.UNKNOWN_OUTCOME
                    : JobCancellationState.CANCEL_REQUESTED;
            Instant recordedAt = parseCancellationTimestamp(prior.get("requestedAt"));
            CanonicalRenderCancellation replayRenderCancellation = activeCanonicalRenderCancellations.get(jobId);
            boolean activeCanonicalRender = !cancellationTerminal(current.status())
                    && replayRenderCancellation != null
                    && replayRenderCancellation.matches(tenantId, principalId, current.requestId());
            if (parentCause != null && !cancellationTerminal(current.status())
                    && !activeCanonicalRender && retryChildCancellation(prior.get("providerOutcome"))) {
                CancellationOutcome retriedOutcome;
                try {
                    String retryProviderId = current.providerId();
                    retriedOutcome = processingProviders.stream()
                            .filter(provider -> provider.providerId().equalsIgnoreCase(retryProviderId))
                            .findFirst()
                            .map(provider -> provider.cancel(tenantId, principalId, requestId, jobId))
                            .orElse(CancellationOutcome.UNSUPPORTED);
                } catch (RuntimeException ambiguous) {
                    retriedOutcome = CancellationOutcome.REQUESTED_UNCONFIRMED;
                }
                current = updateCancellationProviderOutcome(current, requestId, retriedOutcome.name());
                state = retriedOutcome == CancellationOutcome.UNSUPPORTED
                        ? JobCancellationState.UNKNOWN_OUTCOME : JobCancellationState.CANCEL_REQUESTED;
            }
            if (activeCanonicalRender) {
                replayRenderCancellation.request(requestId);
                current = findOwnedJobForCancellation(tenantId, principalId, jobId);
                state = cancellationTerminal(current.status())
                        ? JobCancellationState.ALREADY_TERMINAL : JobCancellationState.CANCEL_REQUESTED;
            }
            JobControl replayControl = activeJobs.get(jobId);
            if (!cancellationTerminal(current.status()) && replayControl != null) {
                ParentCancellationContext replayCause = persistedParentCancellationContext(current);
                if (replayCause != null) replayControl.cancellation().cancel(replayCause);
            }
            return cancellationResponse(current, requestId, state, true, recordedAt);
        }
        if (current.version() != expectedJobVersion) {
            throw new JobCancellationVersionConflictException(expectedJobVersion, current.version());
        }
        if (cancellationTerminal(current.status())) {
            return cancellationResponse(current, requestId, JobCancellationState.ALREADY_TERMINAL,
                    false, Instant.now());
        }
        if (prior != null || developmentCancellation(current.result()) != null) {
            throw new JobCancellationRequestConflictException();
        }

        boolean noDispatchProven = current.status() == JobStatus.ACCEPTED;
        Instant requestedAt = Instant.now();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("operationRef", JOB_CANCELLATION_OPERATION);
        request.put("requestId", requestId);
        request.put("originCorrelationId", parentCause == null
                ? UUID.randomUUID().toString() : parentCause.originCorrelationId());
        request.put("requestFingerprint", fingerprint);
        request.put("expectedJobVersion", expectedJobVersion);
        request.put("reason", normalizedReason);
        request.put("state", "CANCEL_REQUESTED");
        request.put("providerOutcome", noDispatchProven ? "NO_DISPATCH" : "DISPATCH_STARTED");
        request.put("requestedAt", requestedAt.toString());
        if (parentCause != null) {
            request.put("parentCancellationCause", Map.of(
                    "parentJobId", parentCause.parentJobId(),
                    "parentCancellationRequestId", parentCause.cancellationRequestId(),
                    "parentCancellationEventId", parentCause.cancellationEventId()));
        }
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("cancellationRequest", Map.copyOf(request));
        ProcessingJob reserved = copyJobWithResult(current, result);
        try {
            if (noDispatchProven && current.jobType() == JobType.TRANSCODE
                    && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(current.canonicalTargetOperationRef())
                    && Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                            .equals(current.canonicalTargetOperationVersion())
                    && jobStore.supportsAtomicReservedTranscodeCancellation()) {
                ProcessingJob cancelled = confirmedCancellation(reserved, "NO_DISPATCH_PROVEN");
                cancelled = jobStore.cancelReservedTranscode(current, reserved, cancelled,
                        cancellationRequestIntent(reserved), lifecycleEvent(reserved, cancelled, "INTERNAL"));
                JobControl control = activeJobs.get(jobId);
                if (control != null) control.cancellation().cancel(persistedParentCancellationContext(cancelled));
                return cancellationResponse(cancelled, requestId, JobCancellationState.ALREADY_TERMINAL,
                        false, requestedAt);
            }
            reserved = jobStore.supportsAtomicCancellationRequestLifecycleIntent()
                    ? jobStore.updateWithCancellationRequestIntent(
                            current, reserved, cancellationRequestIntent(reserved))
                    : jobStore.update(current, reserved);
        } catch (MediaRuntimeContracts.MediaJobStoreConflictException conflict) {
            ProcessingJob latest = findOwnedJobForCancellation(tenantId, principalId, jobId);
            Map<String, Object> racedRequest = canonicalCancellationRequest(latest.result());
            if (racedRequest != null && requestId.equals(racedRequest.get("requestId"))
                    && fingerprint.equals(racedRequest.get("requestFingerprint"))) {
                latest = resumeTranscodeCancellation(latest);
                JobCancellationState state = cancellationTerminal(latest.status())
                        ? JobCancellationState.ALREADY_TERMINAL
                        : "UNKNOWN".equals(racedRequest.get("providerOutcome"))
                        || "DISPATCH_STARTED".equals(racedRequest.get("providerOutcome"))
                        ? JobCancellationState.UNKNOWN_OUTCOME
                        : JobCancellationState.CANCEL_REQUESTED;
                return cancellationResponse(latest, requestId, state, true,
                        parseCancellationTimestamp(racedRequest.get("requestedAt")));
            }
            if (latest.version() != expectedJobVersion) {
                throw new JobCancellationVersionConflictException(expectedJobVersion, latest.version());
            }
            throw new JobCancellationRequestConflictException();
        }

        JobControl control = activeJobs.get(jobId);
        ParentCancellationContext cancellationContext = persistedParentCancellationContext(reserved);
        if (noDispatchProven) {
            // A durable typed reservation can be finalized without waiting for its queued worker.
            // The store locks the job and proves the sole attempt has no lease, marker or output.
            if (jobStore.durable() && current.jobType() == JobType.TRANSCODE
                    && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(current.canonicalTargetOperationRef())) {
                try {
                    finalizeScheduledTranscodeCancellation(reserved);
                } catch (IllegalStateException raced) {
                    ProcessingJob latest = jobStore.find(tenantId, jobId).orElseThrow();
                    if (latest.status() == JobStatus.ACCEPTED) throw raced;
                    // Activation or another terminal transition won the lock.
                }
            }
            CanonicalRenderCancellation renderCancellation = activeCanonicalRenderCancellations.get(jobId);
            if (renderCancellation != null && renderCancellation.matches(tenantId, principalId, current.requestId())) {
                renderCancellation.request(requestId);
            }
            if (control != null) control.cancellation().cancel(cancellationContext);
            ProcessingJob latest = jobStore.find(tenantId, jobId).orElse(reserved);
            return cancellationResponse(latest, requestId,
                    cancellationTerminal(latest.status())
                            ? JobCancellationState.ALREADY_TERMINAL : JobCancellationState.CANCEL_REQUESTED,
                    false, requestedAt);
        }

        CanonicalRenderCancellation renderCancellation = activeCanonicalRenderCancellations.get(jobId);
        if (renderCancellation != null && renderCancellation.matches(tenantId, principalId, current.requestId())) {
            renderCancellation.request(requestId);
            ProcessingJob latest = findOwnedJobForCancellation(tenantId, principalId, jobId);
            return cancellationResponse(latest, requestId,
                    cancellationTerminal(latest.status())
                            ? JobCancellationState.ALREADY_TERMINAL : JobCancellationState.CANCEL_REQUESTED,
                    false, requestedAt);
        }

        // The typed provider may finish synchronously when cancel is invoked. Publish the
        // persisted cancellation signal first so its exact no-effect receipt can be
        // reconciled even if the submit delegation has since expired.
        boolean signalTranscodeFirst = control != null && current.jobType() == JobType.TRANSCODE
                && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(current.canonicalTargetOperationRef())
                && Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(current.canonicalTargetOperationVersion());
        if (signalTranscodeFirst) control.cancellation().cancel(cancellationContext);
        CancellationOutcome providerOutcome;
        try {
            String cancellationProviderId = current.providerId();
            providerOutcome = processingProviders.stream()
                    .filter(provider -> provider.providerId().equalsIgnoreCase(cancellationProviderId))
                    .findFirst()
                    .map(provider -> provider.cancel(tenantId, principalId, requestId, jobId))
                    .orElse(CancellationOutcome.UNSUPPORTED);
        } catch (RuntimeException ambiguous) {
            if (control != null && !signalTranscodeFirst) control.cancellation().cancel(cancellationContext);
            ProcessingJob latest = updateCancellationProviderOutcome(
                    reserved, requestId, "UNKNOWN");
            return cancellationResponse(latest, requestId, cancellationTerminal(latest.status())
                            ? JobCancellationState.ALREADY_TERMINAL : JobCancellationState.UNKNOWN_OUTCOME,
                    false, requestedAt);
        }

        if (control != null && !signalTranscodeFirst) control.cancellation().cancel(cancellationContext);
        ProcessingJob latest = updateCancellationProviderOutcome(
                reserved, requestId, providerOutcome.name());
        return cancellationResponse(latest, requestId, cancellationTerminal(latest.status())
                        ? JobCancellationState.ALREADY_TERMINAL : JobCancellationState.CANCEL_REQUESTED,
                false, requestedAt);
    }

    private MediaLifecycleEventIntent cancellationRequestIntent(ProcessingJob job) {
        Map<String, Object> cancellation = canonicalCancellationRequest(job.result());
        if (cancellation == null || !(cancellation.get("requestId") instanceof String cancellationRequestId)
                || !(cancellation.get("originCorrelationId") instanceof String originCorrelationId)
                || !(cancellation.get("requestedAt") instanceof String requestedAt)) {
            throw new IllegalArgumentException(
                    "Persisted cancellation request identity, origin correlation, and timestamp are required");
        }
        Instant occurredAt = Instant.parse(requestedAt);
        String classification = artifactStore.artifact(job.tenantId(), job.artifactId())
                .map(MediaArtifact::classification)
                .map(MediaRuntime::acceptedEventClassification)
                .orElse("RESTRICTED");
        String causationId = parentCancellationEventId(cancellation);
        return new MediaLifecycleEventIntent(
                cancellationRequestEventId(job.tenantId(), job.jobId(), cancellationRequestId),
                "media.job.cancel_requested", MediaLifecycleEventIntent.EVENT_VERSION,
                job.tenantId(), job.principalId(), originCorrelationId, causationId,
                "processing-job", job.jobId(), job.version(),
                occurredAt, classification, Map.of(
                        "jobId", job.jobId(),
                        "cancellationRequestId", cancellationRequestId,
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));
    }

    private static String cancellationRequestEventId(String tenantId, String jobId, String cancellationRequestId) {
        String identity = "media.job.cancel_requested:" + tenantId + ":" + jobId + ":" + cancellationRequestId;
        UUID stableId = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        return "media:media.job.cancel_requested:" + stableId;
    }

    @SuppressWarnings("unchecked")
    private static String parentCancellationEventId(Map<String, Object> cancellation) {
        Object value = cancellation.get("parentCancellationCause");
        if (!(value instanceof Map<?, ?> cause)) return "";
        Object eventId = cause.get("parentCancellationEventId");
        return eventId instanceof String text ? text : "";
    }

    private static boolean retryChildCancellation(Object providerOutcome) {
        return "DISPATCH_STARTED".equals(providerOutcome)
                || "UNKNOWN".equals(providerOutcome)
                || "REQUESTED_UNCONFIRMED".equals(providerOutcome);
    }

    private static ParentCancellationContext persistedParentCancellationContext(ProcessingJob job) {
        Map<String, Object> request = canonicalCancellationRequest(job.result());
        if (request == null
                || !(request.get("requestId") instanceof String requestId)
                || !(request.get("originCorrelationId") instanceof String originCorrelationId)
                || !(request.get("reason") instanceof String reason)) return null;
        return new ParentCancellationContext(job.tenantId(), job.jobId(), requestId, originCorrelationId,
                cancellationRequestEventId(job.tenantId(), job.jobId(), requestId), reason);
    }

    private ProcessingJob findOwnedJobForCancellation(String tenantId, String principalId, String jobId) {
        return jobStore.find(tenantId, jobId)
                .filter(value -> value.principalId().equals(principalId))
                .orElseThrow(JobCancellationNotFoundException::new);
    }

    private ProcessingJob resumeTranscodeCancellation(ProcessingJob current) {
        Map<String, Object> request = canonicalCancellationRequest(current.result());
        if (!jobStore.durable() || current.status() != JobStatus.ACCEPTED || current.jobType() != JobType.TRANSCODE
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(current.canonicalTargetOperationRef())
                || request == null || !"NO_DISPATCH".equals(request.get("providerOutcome"))) return current;
        try {
            finalizeScheduledTranscodeCancellation(current);
        } catch (IllegalStateException raced) {
            ProcessingJob latest = findOwnedJobForCancellation(current.tenantId(), current.principalId(), current.jobId());
            if (latest.status() == JobStatus.ACCEPTED) throw raced;
            return latest;
        }
        return findOwnedJobForCancellation(current.tenantId(), current.principalId(), current.jobId());
    }

    private JobCancellationResponse cancellationResponse(
            ProcessingJob job, String requestId, JobCancellationState state,
            boolean replayed, Instant observedAt) {
        // Unknown execution is closed to automatic mutation, but is not proven terminal cancellation.
        if (job.status() == JobStatus.OUTCOME_UNKNOWN) state = JobCancellationState.UNKNOWN_OUTCOME;
        List<String> attemptStates = jobStore.latestAttempt(job.tenantId(), job.jobId())
                .map(attempt -> List.of(attempt.status().name())).orElseGet(List::of);
        return new JobCancellationResponse(JOB_CANCELLATION_OPERATION, requestId, requestId,
                state, replayed, observedAt, job.jobId(), job.status().name(), attemptStates,
                "/api/v1/jobs/" + job.jobId(), false, projectJobView(job));
    }

    private ProcessingJob updateCancellationProviderOutcome(
            ProcessingJob reserved, String requestId, String providerOutcome) {
        ProcessingJob current = jobStore.find(reserved.tenantId(), reserved.jobId()).orElse(reserved);
        if (cancellationTerminal(current.status())) return current;
        Map<String, Object> request = canonicalCancellationRequest(current.result());
        if (request == null || !requestId.equals(request.get("requestId"))) return current;
        request.put("providerOutcome", providerOutcome);
        request.put("updatedAt", Instant.now().toString());
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("cancellationRequest", Map.copyOf(request));
        try {
            return jobStore.update(current, copyJobWithResult(current, result));
        } catch (MediaRuntimeContracts.MediaJobStoreConflictException raced) {
            return jobStore.find(reserved.tenantId(), reserved.jobId()).orElse(current);
        }
    }

    private static ProcessingJob copyJobWithResult(ProcessingJob current, Map<String, Object> result) {
        return new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(), current.principalId(),
                current.artifactId(), current.jobType(), current.providerId(), current.status(),
                current.createdAt(), current.startedAt(), current.completedAt(), Map.copyOf(result),
                current.failureCode(), current.version() + 1, current.expectedArtifactVersion(),
                current.requestFingerprint(), current.canonicalTargetOperationRef(),
                current.canonicalTargetOperationVersion());
    }

    private static boolean cancellationTerminal(JobStatus status) {
        return status == JobStatus.COMPLETED || status == JobStatus.FAILED || status == JobStatus.CANCELLED
                || status == JobStatus.OUTCOME_UNKNOWN;
    }

    private static ProcessingJob confirmedCancellation(ProcessingJob current, String providerOutcome) {
        Map<String, Object> request = canonicalCancellationRequest(current.result());
        if (request == null) throw new IllegalArgumentException("durable cancellation request is required");
        request.put("state", "CANCELLED");
        request.put("providerOutcome", providerOutcome);
        request.put("finalizedAt", Instant.now().toString());
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("cancellationRequest", Map.copyOf(request));
        return transition(current, JobStatus.CANCELLED, result, "CANCELLED");
    }

    private static boolean hasCanonicalCancellation(ProcessingJob job) {
        return canonicalCancellationRequest(job.result()) != null;
    }

    /**
     * Recording an already proven stop does not dispatch or disclose a submit-operation effect.
     * The separately authorized cancel request must already be durable. The terminal store still
     * checks the exact attempt, lease, receipt and job revision atomically.
     */
    static boolean provenTranscodeCancellation(ProcessingJob job, ProcessingAttempt attempt,
            ProviderSubmission submission, boolean matchingProvider, boolean signalled) {
        if (!matchingProvider || !signalled || job == null || attempt == null || submission == null
                || job.jobType() != JobType.TRANSCODE || job.status() != JobStatus.RUNNING
                || attempt.executionKind() != com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind.PROVIDER
                || !job.tenantId().equals(attempt.tenantId()) || !job.jobId().equals(attempt.jobId())
                || !job.requestId().equals(attempt.requestId()) || !job.providerId().equals(attempt.providerId())
                || !matchesCancellationFingerprint(job, attempt)
                || submission.finality() != AttemptFinality.NO_EFFECT_PROVEN || !submission.result().isEmpty()
                || attempt.providerOperationId().isBlank() || attempt.providerReceiptId().isBlank()
                || !attempt.providerOperationId().equals(submission.providerOperationId())
                || !attempt.providerReceiptId().equals(submission.providerReceiptId())) return false;
        Map<String, Object> request = canonicalCancellationRequest(job.result());
        if (request == null || !JOB_CANCELLATION_OPERATION.equals(request.get("operationRef"))
                || !"CANCEL_REQUESTED".equals(request.get("state")) || request.containsKey("parentCancellationCause")
                || !(request.get("requestId") instanceof String id)
                || !id.matches("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}")
                || !(request.get("reason") instanceof String reason)
                || !Set.of("USER_REQUEST", "POLICY_CHANGE", "ADMINISTRATIVE_STOP").contains(reason)) return false;
        Object version = request.get("expectedJobVersion");
        if (!(version instanceof Integer || version instanceof Long)) return false;
        long expectedVersion = ((Number) version).longValue();
        return expectedVersion > 0 && expectedVersion < job.version()
                && jobCancellationFingerprint(job.tenantId(), job.principalId(), job.jobId(), id, expectedVersion,
                        reason, null).equals(request.get("requestFingerprint"));
    }

    private static boolean matchesCancellationFingerprint(ProcessingJob job, ProcessingAttempt attempt) {
        if (job.requestFingerprint().equals(attempt.requestFingerprint())) return true;
        // TranscodeActivation stores the tagged submission digest and the bare attempt SHA-256.
        return attempt.attemptNumber() == 1
                && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                && Objects.equals(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION, job.canonicalTargetOperationVersion())
                && ("sha256:" + attempt.requestFingerprint()).equals(job.requestFingerprint());
    }

    private static String cancellationReason(String reason) {
        String value = reason == null || reason.isBlank() ? "USER_REQUEST" : reason;
        if (!Set.of("USER_REQUEST", "POLICY_CHANGE", "ADMINISTRATIVE_STOP").contains(value)) {
            throw new IllegalArgumentException("reason is outside the cancellation request enum");
        }
        return value;
    }

    private static void requireCanonicalCancellationId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}")) {
            throw new IllegalArgumentException("requestId must be a bounded opaque cancellation identity");
        }
    }

    private static String jobCancellationFingerprint(
            String tenantId, String principalId, String jobId, String requestId,
            long expectedJobVersion, String reason, ParentCancellationContext parentCause) {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream output = new java.io.DataOutputStream(bytes);
            List<String> values = new ArrayList<>(List.of(JOB_CANCELLATION_OPERATION, tenantId, principalId,
                    jobId, requestId, Long.toString(expectedJobVersion), reason));
            if (parentCause != null) {
                values.addAll(List.of(parentCause.parentJobId(), parentCause.cancellationRequestId(),
                        parentCause.originCorrelationId(), parentCause.cancellationEventId()));
            }
            for (String value : values) {
                byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                output.writeInt(encoded.length);
                output.write(encoded);
            }
            output.flush();
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(bytes.toByteArray()));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("Unable to encode cancellation request identity", impossible);
        }
    }

    private static String childCancellationRequestId(
            String tenantId, String parentJobId, String parentCancellationRequestId, String childJobId) {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream output = new java.io.DataOutputStream(bytes);
            for (String value : List.of(tenantId, parentJobId, parentCancellationRequestId, childJobId)) {
                byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                output.writeInt(encoded.length);
                output.write(encoded);
            }
            output.flush();
            String digest = java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
            return "media-child-cancel-v1-" + digest;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("Unable to encode child cancellation identity", impossible);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> canonicalCancellationRequest(Map<String, Object> result) {
        Object value = result.get("cancellationRequest");
        if (!(value instanceof Map<?, ?> map)) return null;
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, entry) -> { if (key instanceof String text) copy.put(text, entry); });
        return copy;
    }

    private static Instant parseCancellationTimestamp(Object value) {
        if (value instanceof String text) {
            try { return Instant.parse(text); } catch (RuntimeException ignored) { }
        }
        return Instant.now();
    }

    /** @deprecated Cancellation requires the authenticated principal that owns the job. */
    @Deprecated
    public ProcessingJob cancel(String tenantId, String jobId) {
        throw new SecurityException("Authenticated principal is required to cancel a Media job");
    }

    @Override
    public JobCancellation cancelJob(String tenantId, String principalId, String jobId) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "Media job cancellation requires a stable requestId and expected job version");
    }

    public ProcessingJob cancel(String tenantId, String principalId, String jobId) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "Media job cancellation requires a stable requestId and expected job version");
    }

    /**
     * Replay-safe cancellation request for the signed DEV_ONLY command surface. The request key
     * and its dispatch phase are persisted on the job row before provider cancellation is called.
     * A repeated request returns that durable observation and never dispatches a second cancel.
     * This method deliberately admits only in-process LOCAL providers; production cancellation
     * remains governed by its separate owner wire and admission contract.
     */
    public record DevOnlyJobCancellationResult(
            String schemaVersion,
            String scope,
            String requestId,
            String outcome,
            boolean replayed,
            MediaJobView job) { }

    public DevOnlyJobCancellationResult cancelLocalDevelopmentJob(
            String tenantId, String principalId, String jobId, String requestId, Long expectedVersion) {
        ensureOpen();
        if (!"dev".equals(config.profile())) {
            throw new DevJobCancellationNotAdmittedException();
        }
        requirePrincipal(principalId);
        requireCancellationId(requestId);
        if (expectedVersion != null && expectedVersion < 1) {
            throw new IllegalArgumentException("expectedVersion must be positive");
        }
        ProcessingJob current = findOwnedJob(tenantId, principalId, jobId);
        String fingerprint = cancellationFingerprint(tenantId, principalId, jobId, requestId, expectedVersion);
        Map<String, Object> prior = developmentCancellation(current.result());
        if (prior != null) return replayDevelopmentCancellation(current, prior, requestId, fingerprint);
        if (terminal(current.status())) {
            return devCancellationResult(current, requestId, "ALREADY_TERMINAL", false);
        }
        if (expectedVersion != null && current.version() != expectedVersion) {
            throw new DevJobCancellationVersionConflictException(expectedVersion, current.version());
        }
        MediaProcessingProvider provider = processingProviders.stream()
                .filter(candidate -> candidate.providerId().equalsIgnoreCase(current.providerId()))
                .findFirst().orElse(null);
        if (provider == null || provider.processingBoundary() != ProcessingBoundary.LOCAL) {
            throw new DevJobCancellationNotAdmittedException();
        }

        ProcessingJob reserved = developmentCancellation(current, requestId, fingerprint, expectedVersion,
                "DISPATCH_STARTED", "");
        try {
            reserved = jobStore.update(current, reserved);
        } catch (com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException raced) {
            ProcessingJob latest = findOwnedJob(tenantId, principalId, jobId);
            Map<String, Object> latestCancellation = developmentCancellation(latest.result());
            if (latestCancellation != null) {
                return replayDevelopmentCancellation(latest, latestCancellation, requestId, fingerprint);
            }
            if (terminal(latest.status())) return devCancellationResult(latest, requestId, "ALREADY_TERMINAL", true);
            throw new DevJobCancellationConflictException();
        }

        final CancellationOutcome providerOutcome;
        try {
            // The stable cancel request ID is the provider correlation identity for this one
            // local dispatch. The job's submission request identity remains in the job row.
            providerOutcome = java.util.Objects.requireNonNull(
                    provider.cancel(tenantId, principalId, requestId, jobId),
                    "LOCAL provider returned no cancellation outcome");
        } catch (RuntimeException ambiguous) {
            try {
                ProcessingJob latest = markDevelopmentCancellationOutcome(
                        reserved, "OUTCOME_UNKNOWN", "UNKNOWN", false, false);
                return devCancellationResult(latest, requestId, "OUTCOME_UNKNOWN", false);
            } catch (com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException raced) {
                ProcessingJob latest = findOwnedJob(tenantId, principalId, jobId);
                String racedOutcome = terminal(latest.status()) ? "TERMINAL_RACE" : "OUTCOME_UNKNOWN";
                return devCancellationResult(latest, requestId, racedOutcome, false);
            }
        }

        JobControl control = activeJobs.get(jobId);
        boolean runtimeCancellationSignal = control != null;
        String outcome = providerOutcome == CancellationOutcome.UNSUPPORTED && runtimeCancellationSignal
                ? "REQUESTED_UNCONFIRMED" : switch (providerOutcome) {
            case CONFIRMED -> "CONFIRMED";
            case REQUESTED_UNCONFIRMED -> "REQUESTED_UNCONFIRMED";
            case UNSUPPORTED -> "UNSUPPORTED";
        };
        try {
            ProcessingJob latest = markDevelopmentCancellationOutcome(
                    reserved, outcome,
                    providerOutcome == CancellationOutcome.CONFIRMED ? "CONFIRMED" : providerOutcome.name(),
                    providerOutcome == CancellationOutcome.CONFIRMED, runtimeCancellationSignal);
            if (providerOutcome == CancellationOutcome.REQUESTED_UNCONFIRMED
                    || providerOutcome == CancellationOutcome.UNSUPPORTED && runtimeCancellationSignal) {
                if (control != null) control.cancellation().cancel();
            } else if (providerOutcome == CancellationOutcome.CONFIRMED) {
                if (control != null) {
                    control.cancellation().cancel();
                    control.future().cancel(true);
                }
            }
            return devCancellationResult(latest, requestId, outcome, false);
        } catch (com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException raced) {
            ProcessingJob latest = findOwnedJob(tenantId, principalId, jobId);
            String racedOutcome = terminal(latest.status()) ? "TERMINAL_RACE" : "OUTCOME_UNKNOWN";
            return devCancellationResult(latest, requestId, racedOutcome, false);
        }
    }

    public static final class DevJobCancellationConflictException extends IllegalStateException {
        public DevJobCancellationConflictException() { super("a different cancellation request already owns this job"); }
    }

    public static final class DevJobCancellationVersionConflictException extends IllegalStateException {
        private final long expected;
        private final long actual;
        public DevJobCancellationVersionConflictException(long expected, long actual) {
            super("Media job version changed before cancellation was reserved");
            this.expected = expected;
            this.actual = actual;
        }
        public long expected() { return expected; }
        public long actual() { return actual; }
    }

    public static final class DevJobCancellationNotAdmittedException extends IllegalStateException {
        public DevJobCancellationNotAdmittedException() { super("local-development cancellation requires a LOCAL provider"); }
    }

    private ProcessingJob findOwnedJob(String tenantId, String principalId, String jobId) {
        return jobStore.find(tenantId, jobId)
                .filter(value -> value.principalId().equals(principalId))
                .orElseThrow(() -> new IllegalArgumentException("Media job not found: " + jobId));
    }

    private ProcessingJob markDevelopmentCancellationOutcome(
            ProcessingJob reserved, String outcome, String providerOutcome,
            boolean confirmed, boolean runtimeCancellationSignal) {
        Map<String, Object> result = new LinkedHashMap<>(reserved.result());
        Map<String, Object> record = new LinkedHashMap<>(developmentCancellation(result));
        record.put("outcome", outcome);
        record.put("providerOutcome", providerOutcome);
        record.put("runtimeCancellationSignal", runtimeCancellationSignal);
        record.put("updatedAt", Instant.now().toString());
        result.put("devOnlyCancellation", Map.copyOf(record));
        if (confirmed) {
            return jobStore.update(reserved,
                    transition(reserved, JobStatus.CANCELLED, Map.copyOf(result), "CANCELLED"));
        }
        ProcessingJob updated = new ProcessingJob(
                reserved.jobId(), reserved.requestId(), reserved.tenantId(), reserved.principalId(),
                reserved.artifactId(), reserved.jobType(), reserved.providerId(), reserved.status(),
                reserved.createdAt(), reserved.startedAt(), reserved.completedAt(), Map.copyOf(result),
                reserved.failureCode(), reserved.version() + 1, reserved.expectedArtifactVersion(),
                reserved.requestFingerprint(), reserved.canonicalTargetOperationRef(),
                reserved.canonicalTargetOperationVersion());
        return jobStore.update(reserved, updated);
    }

    private ProcessingJob developmentCancellation(
            ProcessingJob current, String requestId, String fingerprint, Long expectedVersion,
            String outcome, String providerOutcome) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("operationRef", DEV_ONLY_JOB_CANCELLATION_OPERATION);
        record.put("requestId", requestId);
        record.put("requestFingerprint", fingerprint);
        if (expectedVersion != null) record.put("expectedVersion", expectedVersion);
        record.put("reservedVersion", current.version());
        record.put("outcome", outcome);
        record.put("providerOutcome", providerOutcome);
        record.put("runtimeCancellationSignal", false);
        record.put("createdAt", Instant.now().toString());
        record.put("updatedAt", Instant.now().toString());
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("devOnlyCancellation", Map.copyOf(record));
        return new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(), current.principalId(),
                current.artifactId(), current.jobType(), current.providerId(), current.status(), current.createdAt(),
                current.startedAt(), current.completedAt(), Map.copyOf(result), current.failureCode(),
                current.version() + 1, current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> developmentCancellation(Map<String, Object> result) {
        Object value = result.get("devOnlyCancellation");
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, entry) -> { if (key instanceof String text) copy.put(text, entry); });
            return copy;
        }
        return null;
    }

    private DevOnlyJobCancellationResult replayDevelopmentCancellation(
            ProcessingJob job, Map<String, Object> prior, String requestId, String fingerprint) {
        if (!requestId.equals(prior.get("requestId")) || !fingerprint.equals(prior.get("requestFingerprint"))) {
            throw new DevJobCancellationConflictException();
        }
        String outcome = prior.get("outcome") instanceof String text ? text : "OUTCOME_UNKNOWN";
        if ("DISPATCH_STARTED".equals(outcome)) outcome = "OUTCOME_UNKNOWN";
        return devCancellationResult(job, requestId, outcome, true);
    }

    private DevOnlyJobCancellationResult devCancellationResult(
            ProcessingJob job, String requestId, String outcome, boolean replayed) {
        return new DevOnlyJobCancellationResult("media.dev.job-cancellation-result.v1", "DEV_ONLY",
                requestId, outcome, replayed, projectJobView(job));
    }

    private static void requireCancellationId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("cancellation requestId must be a bounded opaque ID");
        }
    }

    private static String cancellationFingerprint(
            String tenantId, String principalId, String jobId, String requestId, Long expectedVersion) {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream output = new java.io.DataOutputStream(bytes);
            for (String value : java.util.List.of(DEV_ONLY_JOB_CANCELLATION_OPERATION,
                    tenantId, principalId, jobId, requestId,
                    expectedVersion == null ? "" : expectedVersion.toString())) {
                byte[] encoded = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                output.writeInt(encoded.length);
                output.write(encoded);
            }
            output.flush();
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("Unable to encode cancellation identity", impossible);
        }
    }

    private ProcessingJob cancelOwnedJob(String tenantId, String principalId, String jobId) {
        ProcessingJob current = jobStore.find(tenantId, jobId)
                .filter(value -> value.principalId().equals(principalId))
                .orElseThrow(() -> new IllegalArgumentException("Media job not found: " + jobId));
        return cancelOwnedJob(current);
    }

    private ProcessingJob cancelOwnedJob(ProcessingJob current) {
        String tenantId = current.tenantId();
        String jobId = current.jobId();
        if (terminal(current.status())) return current;
        JobControl control = activeJobs.get(jobId);
        CancellationOutcome providerOutcome = processingProviders.stream()
                .filter(provider -> provider.providerId().equalsIgnoreCase(current.providerId()))
                .findFirst()
                .map(provider -> provider.cancel(
                        tenantId, current.principalId(), current.requestId(), jobId))
                .orElse(CancellationOutcome.UNSUPPORTED);

        final ProcessingJob stored;
        try {
            if (providerOutcome == CancellationOutcome.CONFIRMED) {
                stored = jobStore.update(current,
                        transition(current, JobStatus.CANCELLED,
                                Map.of("cancellationOutcome", CancellationOutcome.CONFIRMED.name()),
                                "CANCELLED"));
                if (control != null) {
                    control.cancellation().cancel();
                    control.future().cancel(true);
                }
                audit.info("MEDIA_JOB_CANCELLED tenantId={} jobId={} provider={} cancellationOutcome={}",
                        tenantId, jobId, current.providerId(), providerOutcome);
            } else {
                stored = jobStore.update(current, cancellationRequested(current, providerOutcome));
                // Persist the parent cancellation request before waking a provider that
                // can propagate it to durable child operations. REQUESTED_UNCONFIRMED
                // never cancels the parent future: child readback still determines
                // whether the parent may become terminal.
                if (providerOutcome == CancellationOutcome.REQUESTED_UNCONFIRMED && control != null) {
                    control.cancellation().cancel();
                }
                audit.info("MEDIA_JOB_CANCEL_REQUESTED tenantId={} jobId={} provider={} cancellationOutcome={} status={}",
                        tenantId, jobId, current.providerId(), providerOutcome, stored.status());
            }
        } catch (com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException concurrentTransition) {
            // Provider cancellation can race with completion/failure or another cancellation.
            // A stale confirmation cannot rewrite the newer state or report false cancellation.
            ProcessingJob latest = jobStore.find(tenantId, jobId).orElseThrow(() -> concurrentTransition);
            if (terminal(latest.status())) return latest;
            throw concurrentTransition;
        }

        return stored;
    }

    public StreamSessionRegistration openStream(StreamSessionRequest request) {
        ensureOpen();
        MediaStreamingProvider provider = selectStreamingProvider(request);
        if (config.productionLike() || provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "AUTHENTICATED_IDENTITY",
                    "authenticated Media identity is required to open an externally effective stream");
        }
        return openStream(request, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                request.tenantId(), request.principalId(), clock.instant()), provider);
    }

    public StreamSessionRegistration openStream(
            StreamSessionRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return openStream(request, authenticated, (String) null);
    }

    StreamSessionRegistration openStream(
            StreamSessionRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId) {
        ensureOpen();
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException("Media stream request does not match the authenticated principal");
        }
        return openStream(request, authenticated, selectStreamingProvider(request), null, 0, workspaceId);
    }

    /** Opens a new source-bound canonical session without changing the legacy HTTP request shape. */
    /**
     * Compatibility entrypoint that fails closed because it carries no host-retained workspace context.
     * Callers that own authenticated host context must use the workspace-aware overload.
     */
    public StreamSessionRegistration openCanonicalStreamSession(
            CanonicalStreamSessionOpenRequest canonicalRequest,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return openCanonicalStreamSession(canonicalRequest, authenticated, null);
    }

    /** Opens a canonical stream with the workspace selected and retained by the authenticated host. */
    StreamSessionRegistration openCanonicalStreamSession(
            CanonicalStreamSessionOpenRequest canonicalRequest,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String workspaceId) {
        ensureOpen();
        java.util.Objects.requireNonNull(canonicalRequest, "canonicalRequest");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        StreamSessionRequest request = canonicalRequest.sessionRequest();
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException("Media stream request does not match the authenticated principal");
        }
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "WORKSPACE_CONTEXT",
                    "a host-retained workspace is required to open a canonical stream");
        }
        return openStream(request, authenticated, selectStreamingProvider(request),
                canonicalRequest.sourceRef(), canonicalRequest.sequenceStart(), workspaceId);
    }

    private StreamSessionRegistration openStream(
            StreamSessionRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaStreamingProvider provider) {
        return openStream(request, authenticated, provider, null, 0, null);
    }

    private StreamSessionRegistration openStream(
            StreamSessionRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaStreamingProvider provider,
            String sourceRef,
            long sequenceStart) {
        return openStream(request, authenticated, provider, sourceRef, sequenceStart, null);
    }

    private StreamSessionRegistration openStream(
            StreamSessionRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaStreamingProvider provider,
            String sourceRef,
            long sequenceStart,
            String workspaceId) {
        ConsentDecision consent = verifiedStreamConsent(
                authenticated.tenantId(), authenticated.principalId(), request.governanceContext(),
                "stream:" + request.streamKind().name(), provider);
        requireStreamSourceAdmission(provider);
        String sessionId = UUID.randomUUID().toString();
        String token = connectionToken();
        Instant now = clock.instant();
        Map<String, Object> metadata = governedStreamMetadata(request.metadata(), request.governanceContext(), consent);
        StreamSession opening = new StreamSession(
                authenticated.tenantId(), sessionId, authenticated.principalId(), request.streamKind(),
                provider.providerId(), StreamState.OPEN, sequenceStart - 1, 0L, request.maximumBufferedBytes(), 0,
                now.plus(request.leaseDuration()), now, now, null, metadata, 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, request.clockDomainRef(),
                sourceRef, sequenceStart);
        MediaLifecycleEventIntent openedEvent = new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + sessionId + ":" + opening.version(),
                "media.stream.opened", MediaLifecycleEventIntent.EVENT_VERSION,
                opening.tenantId(), opening.principalId(), request.correlationId(), "",
                "stream-session", opening.sessionId(), opening.version(), opening.createdAt(),
                acceptedEventClassification(request.governanceContext().classification().name()),
                Map.of(
                        "streamSessionId", opening.sessionId(),
                        "streamKind", opening.streamKind().name(),
                        "streamState", StreamState.OPEN.name()));
        boolean atomicOpenEvent = streamStore.supportsAtomicStreamOpenedLifecycleEvent();
        StreamSession session;
        if (config.streamReconnectBudget() >= 0) {
            session = streamStore.createWithLeasePolicy(opening, hash(token),
                    atomicOpenEvent ? openedEvent : null, workspaceId, config.streamReconnectBudget());
        } else if (atomicOpenEvent) {
            session = streamStore.createWithLifecycleIntent(opening, hash(token), openedEvent, workspaceId);
        } else if (workspaceId != null) {
            // Non-event stores still need to retain the host-derived workspace so later interactive actions
            // can re-resolve current membership against this exact session attribution.
            session = streamStore.createWithLifecycleIntent(opening, hash(token), null, workspaceId);
        } else {
            session = streamStore.create(opening, hash(token));
        }
        activeStreams.put(streamKey(authenticated.tenantId(), sessionId),
                new StreamControl(new Cancellation(), provider, request.governanceContext(), consent));
        audit.info("MEDIA_STREAM_OPENED tenantId={} sessionId={} kind={} provider={} maxBufferedBytes={} consentAuthority={}",
                authenticated.tenantId(), sessionId, request.streamKind(), provider.providerId(),
                request.maximumBufferedBytes(), consent.authorityId());
        return new StreamSessionRegistration(session, token);
    }

    boolean matchesCaptureHistory(StreamSession session,
            java.util.function.LongFunction<MediaRuntimeContracts.CaptureFrameProof> source) {
        ensureOpen();
        return streamStore.matchesCaptureHistory(session, source);
    }

    /** A peer grant cannot substitute for current session consent at a source disclosure boundary. */
    boolean captureDisclosureAllowed(StreamSession observed) {
        ensureOpen();
        String key = streamKey(observed.tenantId(), observed.sessionId());
        if (closingStreams.contains(key) || config.productionLike()
                && (consentAuthority == null || !consentAuthority.productionEligible())) return false;
        try {
            var provider = provider(observed.providerId(), observed.streamKind());
            requireStreamSourceAdmission(provider);
            verifiedStreamConsent(observed.tenantId(), observed.principalId(), governanceFromSession(observed),
                    "stream:" + observed.streamKind().name(), provider);
        } catch (MediaCapabilityNotAdmittedException denied) {
            return false;
        }
        // Verification may have blocked while another host reconnected or expired the lease.
        return !closingStreams.contains(key) && stream(observed.tenantId(), observed.principalId(), observed.sessionId())
                .filter(current -> current.version() == observed.version() && current.leaseExpiresAt() != null
                        && current.leaseExpiresAt().isAfter(clock.instant())).isPresent();
    }

    /** Source disclosure requires a live consent authority even for local processing. */
    boolean captureSourceConsentAllowed(StreamSession observed) {
        // verifiedStreamConsent checks readiness immediately before every verification.
        // Keep the explicit presence requirement because local streams can otherwise run without an authority.
        return consentAuthority != null && captureDisclosureAllowed(observed);
    }

    /** Reads only the immutable workspace persisted when this exact owner-scoped stream was opened. */
    Optional<String> streamWorkspaceId(String tenantId, String principalId, String sessionId) {
        ensureOpen();
        return streamStore.streamWorkspaceId(tenantId, principalId, sessionId)
                .filter(workspaceId -> workspaceId != null && !workspaceId.isBlank()
                        && workspaceId.equals(workspaceId.strip()));
    }

    public StreamSession connectStream(String tenantId, String sessionId, String token) {
        ensureOpen();
        Object lock = streamOperationLocks.computeIfAbsent(
                streamKey(tenantId, sessionId), ignored -> new Object());
        synchronized (lock) {
            if (closingStreams.contains(streamKey(tenantId, sessionId))) {
                throw new IllegalStateException("Media stream is closing");
            }
            StreamSession current = requireStream(tenantId, sessionId);
            String tokenHash = hash(token);
            if (!streamStore.tokenMatches(tenantId, sessionId, tokenHash)) {
                throw new SecurityException("Invalid media stream connection token");
            }
            if (current.state() != StreamState.OPEN
                    && current.state() != StreamState.CONNECTED
                    && current.state() != StreamState.DEGRADED) {
                throw new IllegalStateException("Media stream state cannot connect: " + current.state());
            }
            MediaStreamingProvider provider = provider(current.providerId(), current.streamKind());
            MediaGovernanceContext governance = governanceFromSession(current);
            ConsentDecision consent = verifiedStreamConsent(
                    current.tenantId(), current.principalId(), governance,
                    "stream:" + current.streamKind().name(), provider);
            requireStreamSourceAdmission(provider);
            StreamSession connected = streamStore.connect(
                    current, tokenHash, clock.instant().plusSeconds(30));
            activeStreams.put(streamKey(tenantId, sessionId),
                    new StreamControl(new Cancellation(), provider, governance, consent));
            audit.info("MEDIA_STREAM_CONNECTED tenantId={} sessionId={} reconnectCount={} consentAuthority={}",
                    tenantId, sessionId, connected.reconnectCount(), consent.authorityId());
            return connected;
        }
    }

    public StreamSession connectStream(
            String tenantId, String principalId, String sessionId, String token) {
        stream(tenantId, principalId, sessionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Media stream session not found: " + sessionId));
        return connectStream(tenantId, sessionId, token);
    }

    public StreamAck acceptFrame(StreamFrame frame) {
        ensureOpen();
        if (frame.payload().length > config.maximumChunkBytes()) {
            throw new IllegalArgumentException("Stream frame exceeds MEDIA_MAX_CHUNK_BYTES");
        }
        Object lock = streamOperationLocks.computeIfAbsent(
                streamKey(frame.tenantId(), frame.sessionId()), ignored -> new Object());
        synchronized (lock) {
            return acceptFrameLocked(frame, null);
        }
    }

    /**
     * Launcher-local frame seam for an adapter bound to the observed canonical connection
     * generation. The expected generation is checked while holding the same per-session lock as
     * the store reservation, so a stale transport cannot submit into a later reconnect.
     */
    StreamAck acceptFrameForBinding(
            StreamFrame frame,
            int expectedReconnectCount,
            long expectedVersion,
            long expectedLastSequence,
            Instant expectedLeaseExpiry,
            java.util.function.BooleanSupplier sourceCurrent, String fingerprint) {
        ensureOpen();
        if (frame.payload().length > config.maximumChunkBytes()) {
            throw new IllegalArgumentException("Stream frame exceeds MEDIA_MAX_CHUNK_BYTES");
        }
        Object lock = streamOperationLocks.computeIfAbsent(
                streamKey(frame.tenantId(), frame.sessionId()), ignored -> new Object());
        synchronized (lock) {
            return acceptFrameLocked(frame, expectedReconnectCount, expectedVersion,
                    expectedLastSequence, expectedLeaseExpiry, sourceCurrent, fingerprint);
        }
    }

    /** Performs the provider call and cursor commit under the per-session stream fence. */
    private StreamAck acceptFrameLocked(StreamFrame frame, Integer expectedReconnectCount) {
        return acceptFrameLocked(frame, expectedReconnectCount, null, null, null, () -> true, null);
    }

    private void requireCurrentCaptureSource(StreamSession session, java.util.function.BooleanSupplier sourceCurrent) {
        if (!sourceCurrent.getAsBoolean()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED,
                    "STREAM_SOURCE_RIGHTS", "Exact capture source is no longer authorized");
        }
        if (!session.leaseExpiresAt().isAfter(clock.instant())) {
            throw new IllegalStateException("Media stream connection lease expired during source readback");
        }
    }

    private static void validateStreamSourcePosition(StreamSession current, StreamFrame frame) {
        boolean hasSourcePosition = frame.sourceVersion() != null;
        StreamFrameModality modality = frame.modality();
        boolean sourceBoundMultimodal = current.streamKind() == MediaRuntimeContracts.StreamKind.MULTIMODAL
                && (current.sourceRef() != null || current.sourceVersion() != null || hasSourcePosition);
        if (sourceBoundMultimodal && modality == null) {
            throw new IllegalArgumentException(
                    "Source-bound MULTIMODAL stream frame requires an AUDIO or VIDEO modality tag");
        }
        if (modality != null && current.streamKind() != MediaRuntimeContracts.StreamKind.MULTIMODAL) {
            throw new IllegalArgumentException("Per-frame modality tags are only valid for MULTIMODAL streams");
        }
        if (frame.endOfStream()) {
            if (hasSourcePosition || frame.sourcePresentationTime() != null) {
                throw new IllegalArgumentException("Media stream EOS cannot advance a source checkpoint");
            }
            return;
        }
        boolean hasPresentationTime = frame.sourcePresentationTime() != null;
        boolean videoFrame = current.streamKind() == MediaRuntimeContracts.StreamKind.VIDEO
                || current.streamKind() == MediaRuntimeContracts.StreamKind.MULTIMODAL
                        && modality == StreamFrameModality.VIDEO;
        if (videoFrame) {
            if (hasSourcePosition != hasPresentationTime) {
                throw new IllegalArgumentException(
                        "Source-bound VIDEO frame requires one source presentation-time observation");
            }
            if (hasSourcePosition && current.clockDomainRef() == null) {
                throw new IllegalArgumentException(
                        "Source-bound VIDEO frame requires a clockDomainRef bound to its session");
            }
            if (hasPresentationTime
                    && frame.sourcePresentationTime().status() == SourcePresentationTimeStatus.KNOWN
                    && !current.clockDomainRef().equals(frame.sourcePresentationTime().clockId())) {
                throw new IllegalArgumentException(
                        "Source presentation-time clockId does not match the session clockDomainRef");
            }
        } else if (hasPresentationTime) {
            throw new IllegalArgumentException("AUDIO stream frames do not carry source presentation time");
        }
        if (current.sourceVersion() == null) {
            if (current.sourceRef() != null && !hasSourcePosition) {
                throw new IllegalArgumentException(
                        "Source-bound Media stream frame requires its initial source position");
            }
            if (hasSourcePosition && current.lastSequence() != current.sequenceStart() - 1) {
                throw new IllegalStateException("Media stream cannot begin source binding after unbound frames");
            }
            return;
        }
        if (!hasSourcePosition) {
            throw new IllegalArgumentException("Source-bound Media stream frame requires its next source position");
        }
        if (!current.sourceVersion().equals(frame.sourceVersion())
                || current.sourceCursor() == Long.MAX_VALUE - 1
                || frame.sourceCursor() != current.sourceCursor() + 1) {
            throw new IllegalArgumentException("Media stream source position is not the exact next source frame");
        }
    }

    private StreamAck acceptFrameLocked(
            StreamFrame frame,
            Integer expectedReconnectCount,
            Long expectedVersion,
            Long expectedLastSequence,
            Instant expectedLeaseExpiry,
            java.util.function.BooleanSupplier sourceCurrent, String fingerprint) {
        String streamKey = streamKey(frame.tenantId(), frame.sessionId());
        if (closingStreams.contains(streamKey)) {
            throw new IllegalStateException("Media stream is closing");
        }
        StreamSession current = requireStream(frame.tenantId(), frame.sessionId());
        if (expectedReconnectCount != null
                && (current.reconnectCount() != expectedReconnectCount
                        || current.version() != expectedVersion
                        || current.lastSequence() != expectedLastSequence
                        || !java.util.Objects.equals(current.leaseExpiresAt(), expectedLeaseExpiry))) {
            throw new StreamBindingConflictException();
        }
        String tokenHash = hash(frame.connectionToken());
        if (!streamStore.tokenMatches(frame.tenantId(), frame.sessionId(), tokenHash)) {
            throw new SecurityException("Invalid media stream connection token");
        }
        if (current.state() != StreamState.CONNECTED && current.state() != StreamState.DEGRADED) {
            throw new IllegalStateException("Media stream is not connected");
        }
        if (current.leaseExpiresAt() == null || !current.leaseExpiresAt().isAfter(clock.instant())) {
            throw new IllegalStateException("Media stream connection lease expired");
        }
        if (frame.modality() != null && !streamStore.supportsPerFrameModalityCheckpoint()) {
            throw new IllegalArgumentException(
                    "Canonical stream store cannot preserve per-frame modality with the ACK");
        }
        // A configured capture must use its authenticated reader even for EOS. A generic
        // upload has neither an authoritative cursor nor proof that the source was sealed.
        if (MediaGrpcCapture.configuredSession(current) && (expectedReconnectCount == null
                || !frame.endOfStream() && !MediaGrpcCapture.matchesVersion(current, frame.sourceVersion()))) {
            throw new SecurityException("Capture requires its configured source reader and version");
        }
        validateStreamSourcePosition(current, frame);
        if ((frame.sourcePresentationTime() != null || current.sourcePresentationTime() != null)
                && !streamStore.supportsSourcePresentationTimeCheckpoint()) {
            throw new IllegalArgumentException(
                    "Canonical stream store cannot preserve source presentation time with the ACK");
        }
        StreamControl control = activeStreams.computeIfAbsent(
                streamKey,
                ignored -> streamControlFor(current));
        // Preserve the preflight decision before provider admission and any source lookup.
        refreshConsent(current, control);
        var admission = new java.util.concurrent.atomic.AtomicReference<ConsentDecision>();
        requireStreamSourceAdmission(control.provider());
        String attemptId = UUID.randomUUID().toString();
        StreamSession reserved;
        CompletableFuture<StreamAck> future;
        synchronized (control) {
            if (closingStreams.contains(streamKey) || control.cancellation().cancelled()) {
                throw new IllegalStateException("Media stream is closing");
            }
            reserved = streamStore.beginFrame(current, frame.sequence(), attemptId, frame.modality(), () -> {
                requireCurrentCaptureSource(current, sourceCurrent);
                admission.set(refreshConsent(current, control));
                if (closingStreams.contains(streamKey) || control.cancellation().cancelled()) {
                    throw new IllegalStateException("Media stream is closing");
                }
            });
            requireReservedStreamFrame(current, reserved, frame.sequence(), attemptId, frame.modality());
            try {
                if (reserved.leaseAuthority() != null) streamStore.requireCurrentLeaseForDispatch(reserved);
                future = control.provider().accept(
                        new StreamContext(reserved, control.cancellation(), java.util.Objects.requireNonNull(admission.get()),
                                control.governance()), frame);
            } catch (RuntimeException failure) {
                workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                        MediaWorkflowMetrics.Outcome.UNKNOWN);
                throw unknownFrameOutcome("Media stream frame processing outcome is unknown", reserved, failure);
            } catch (Error failure) {
                markStreamOutcomeUnknown(reserved, failure);
                throw failure;
            }
            if (future != null) activeStreamFrames.put(streamKey, future);
        }
        if (future == null) {
            IllegalStateException failure =
                    new IllegalStateException("Media streaming provider returned a null future");
            workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                    MediaWorkflowMetrics.Outcome.UNKNOWN);
            throw unknownFrameOutcome("Media stream frame processing outcome is unknown", reserved, failure);
        }
        boolean frameAcknowledgementPersisted = false;
        try {
            StreamAck ack = future.copy()
                    .orTimeout(config.jobTimeout().toMillis(), TimeUnit.MILLISECONDS)
                    .join();
            if (ack.acceptedSequence() != frame.sequence()) {
                throw new IllegalStateException("Media streaming provider acknowledged a different sequence");
            }
            if (ack.bufferedBytes() > current.maximumBufferedBytes()) {
                throw new IllegalStateException("Media streaming provider exceeded the session buffer limit");
            }
            StreamSession recorded;
            synchronized (control) {
                if (closingStreams.contains(streamKey) || control.cancellation().cancelled()) {
                    throw new java.util.concurrent.CancellationException(
                            "Media stream close fenced the uncommitted frame acknowledgement");
                }
                // The provider may have completed after consent was revoked or expired. Re-read
                // the configured authority at the finality boundary; if it no longer permits the
                // stream, leave the durable reservation UNKNOWN rather than committing an ACK.
                Runnable revalidate = () -> {
                    requireCurrentCaptureSource(reserved, sourceCurrent);
                    refreshConsent(reserved, control);
                };
                recorded = fingerprint == null
                        ? streamStore.recordFrame(reserved, frame.sequence(), ack.bufferedBytes(), frame.endOfStream(),
                                frame.sourceVersion(), frame.sourceCursor(), frame.sourcePresentationTime(),
                                frame.modality(), revalidate)
                        : streamStore.recordCaptureFrame(reserved, frame.sequence(), ack.bufferedBytes(),
                                frame.sourceVersion(), frame.sourceCursor(), frame.sourcePresentationTime(),
                                frame.modality(), fingerprint, revalidate);
                requireCommittedStreamFrame(reserved, recorded, frame, ack);
            }
            frameAcknowledgementPersisted = true;
            workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                    MediaWorkflowMetrics.Outcome.SUCCESS);
            return new StreamAck(ack.acceptedSequence(), ack.bufferedBytes(), ack.backpressured());
        } catch (java.util.concurrent.CompletionException failure) {
            Throwable cause = unwrap(failure);
            if (cause instanceof TimeoutException) {
                cancelTimedOutStreamFrame(control, future);
                MediaStreamOutcomeUnknownException unknown = unknownFrameOutcome(
                        "Media stream frame processing outcome is unknown", reserved, failure);
                workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                        MediaWorkflowMetrics.Outcome.UNKNOWN);
                throw unknown;
            }
            MediaStreamOutcomeUnknownException unknown = unknownFrameOutcome(
                    "Media stream frame processing outcome is unknown", reserved, failure);
            workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                    MediaWorkflowMetrics.Outcome.UNKNOWN);
            throw unknown;
        } catch (java.util.concurrent.CancellationException failure) {
            MediaStreamOutcomeUnknownException unknown = unknownFrameOutcome(
                    "Media stream frame processing outcome is unknown", reserved, failure);
            workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                    MediaWorkflowMetrics.Outcome.UNKNOWN);
            throw unknown;
        } catch (RuntimeException failure) {
            if (frameAcknowledgementPersisted) {
                throw failure;
            }
            MediaStreamOutcomeUnknownException unknown = unknownFrameOutcome(
                    "Media stream frame processing outcome is unknown", reserved, failure);
            workflowMetrics.recordCaptureFrame(captureMetricKind(current.streamKind()),
                    MediaWorkflowMetrics.Outcome.UNKNOWN);
            throw unknown;
        } catch (Error failure) {
            if (!frameAcknowledgementPersisted) {
                markStreamOutcomeUnknown(reserved, failure);
            }
            throw failure;
        } finally {
            activeStreamFrames.remove(streamKey, future);
        }
    }

    private static void requireReservedStreamFrame(
            StreamSession current, StreamSession reserved, long sequence, String attemptId,
            StreamFrameModality modality) {
        if (reserved == null
                || !current.tenantId().equals(reserved.tenantId())
                || !current.sessionId().equals(reserved.sessionId())
                || !current.principalId().equals(reserved.principalId())
                || current.streamKind() != reserved.streamKind()
                || !current.providerId().equals(reserved.providerId())
                || current.reconnectCount() != reserved.reconnectCount()
                || !Objects.equals(current.sequenceTokenHash(), reserved.sequenceTokenHash())
                || !Objects.equals(current.leaseExpiresAt(), reserved.leaseExpiresAt())
                || !Objects.equals(current.leaseAuthority(), reserved.leaseAuthority())
                || current.state() != reserved.state()
                || current.finality() != reserved.finality()
                || current.version() + 1 != reserved.version()
                || current.lastSequence() != reserved.lastSequence()
                || current.bufferedBytes() != reserved.bufferedBytes()
                || current.maximumBufferedBytes() != reserved.maximumBufferedBytes()
                || !current.metadata().equals(reserved.metadata())
                || current.acknowledgementRevision() != reserved.acknowledgementRevision()
                || current.inFlightSequence() != null
                || current.inFlightFrameModality() != null
                || current.lastFrameModality() != reserved.lastFrameModality()
                || !Objects.equals(sequence, reserved.inFlightSequence())
                || !attemptId.equals(reserved.inFlightAttemptId())
                || reserved.inFlightFrameModality() != modality
                || current.sequenceStart() != reserved.sequenceStart()
                || !Objects.equals(current.sourceRef(), reserved.sourceRef())
                || !Objects.equals(current.clockDomainRef(), reserved.clockDomainRef())
                || !Objects.equals(current.sourceVersion(), reserved.sourceVersion())
                || !Objects.equals(current.sourceCursor(), reserved.sourceCursor())
                || !Objects.equals(current.sourcePresentationTime(), reserved.sourcePresentationTime())) {
            throw new IllegalStateException("Media stream store did not confirm the exact frame reservation");
        }
    }

    private static void requireCommittedStreamFrame(
            StreamSession reserved, StreamSession recorded, StreamFrame frame, StreamAck ack) {
        boolean endOfStream = frame.endOfStream();
        com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime expectedSourcePresentationTime =
                endOfStream ? reserved.sourcePresentationTime() : frame.sourcePresentationTime();
        if (endOfStream
                && reserved.streamKind() == MediaRuntimeContracts.StreamKind.MULTIMODAL
                && frame.modality() == StreamFrameModality.AUDIO) {
            expectedSourcePresentationTime = null;
        }
        if (recorded == null
                || !reserved.tenantId().equals(recorded.tenantId())
                || !reserved.sessionId().equals(recorded.sessionId())
                || !reserved.principalId().equals(recorded.principalId())
                || reserved.streamKind() != recorded.streamKind()
                || !reserved.providerId().equals(recorded.providerId())
                || reserved.reconnectCount() != recorded.reconnectCount()
                || !Objects.equals(reserved.sequenceTokenHash(), recorded.sequenceTokenHash())
                || !Objects.equals(reserved.leaseExpiresAt(), recorded.leaseExpiresAt())
                || reserved.maximumBufferedBytes() != recorded.maximumBufferedBytes()
                || reserved.version() + 1 != recorded.version()
                || reserved.acknowledgementRevision() + 1 != recorded.acknowledgementRevision()
                || frame.sequence() != recorded.lastSequence()
                || ack.bufferedBytes() != recorded.bufferedBytes()
                || recorded.inFlightSequence() != null
                || !recorded.inFlightAttemptId().isEmpty()
                || recorded.inFlightFrameModality() != null
                || reserved.inFlightFrameModality() != frame.modality()
                || recorded.lastFrameModality() != frame.modality()
                || recorded.state() != (endOfStream ? StreamState.DRAINING : reserved.state())
                || recorded.finality() != reserved.finality()
                || !Objects.equals(reserved.clockDomainRef(), recorded.clockDomainRef())
                || !Objects.equals(reserved.sourceRef(), recorded.sourceRef())
                || reserved.sequenceStart() != recorded.sequenceStart()
                || !Objects.equals(endOfStream ? reserved.sourceVersion() : frame.sourceVersion(),
                        recorded.sourceVersion())
                || !Objects.equals(endOfStream ? reserved.sourceCursor() : frame.sourceCursor(),
                        recorded.sourceCursor())
                || !Objects.equals(expectedSourcePresentationTime, recorded.sourcePresentationTime())) {
            throw new IllegalStateException("Media stream store did not confirm the exact frame acknowledgement");
        }
    }

    private static MediaWorkflowMetrics.CaptureKind captureMetricKind(
            com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind kind) {
        return switch (kind) {
            case AUDIO -> MediaWorkflowMetrics.CaptureKind.AUDIO;
            case VIDEO -> MediaWorkflowMetrics.CaptureKind.VIDEO;
            case MULTIMODAL -> MediaWorkflowMetrics.CaptureKind.MULTIMODAL;
        };
    }

    static final class StreamBindingConflictException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        StreamBindingConflictException() {
            super("Media canonical stream binding changed");
        }
    }

    private void markStreamOutcomeUnknown(StreamSession reserved, Throwable triggeringFailure) {
        try {
            streamStore.markFrameOutcomeUnknown(reserved);
        } catch (RuntimeException | Error persistenceFailure) {
            if (persistenceFailure != triggeringFailure) {
                triggeringFailure.addSuppressed(persistenceFailure);
            }
        }
    }

    private MediaStreamOutcomeUnknownException unknownFrameOutcome(
            String message, StreamSession reserved, RuntimeException triggeringFailure) {
        MediaStreamOutcomeUnknownException unknown =
                new MediaStreamOutcomeUnknownException(message, triggeringFailure);
        markStreamOutcomeUnknown(reserved, unknown);
        return unknown;
    }

    public StreamSession closeStream(String tenantId, String sessionId, String token) {
        ensureOpen();
        String streamKey = streamKey(tenantId, sessionId);
        requireStream(tenantId, sessionId);
        if (!streamStore.tokenMatches(tenantId, sessionId, hash(token))) {
            throw new SecurityException("Invalid media stream connection token");
        }
        StreamControl control = activeStreams.get(streamKey);
        if (control == null) {
            closingStreams.add(streamKey);
        } else {
            synchronized (control) {
                closingStreams.add(streamKey);
                control.cancellation().cancel();
                CompletableFuture<StreamAck> activeFrame = activeStreamFrames.get(streamKey);
                if (activeFrame != null) activeFrame.cancel(true);
            }
        }
        Object lock = streamOperationLocks.computeIfAbsent(streamKey, ignored -> new Object());
        synchronized (lock) {
            StreamSession current = requireStream(tenantId, sessionId);
            if (!streamStore.tokenMatches(tenantId, sessionId, hash(token))) {
                throw new SecurityException("Invalid media stream connection token");
            }
            if (current.state() == StreamState.CLOSED) {
                activeStreams.remove(streamKey);
                streamOperationLocks.remove(streamKey, lock);
                closingStreams.remove(streamKey);
                return current;
            }
            StreamControl activeControl = activeStreams.get(streamKey);
            if (current.state() == StreamState.FAILED) {
                if (current.finality() == StreamFinality.UNKNOWN
                        && streamStore.reserveProviderClose(current)) {
                    MediaStreamingProvider provider = activeControl == null
                            ? provider(current.providerId(), current.streamKind())
                            : activeControl.provider();
                    MediaGovernanceContext governance = activeControl == null
                            ? governanceFromSession(current)
                            : activeControl.governance();
                    ConsentDecision terminationConsent = provider.processingBoundary() == ProcessingBoundary.LOCAL
                            ? ConsentDecision.unverified()
                            : activeControl == null ? consentFromSession(current) : activeControl.consent();
                    Cancellation cancellation = activeControl == null
                            ? new Cancellation() : activeControl.cancellation();
                    activeStreams.remove(streamKey);
                    cancellation.cancel();
                    try {
                        provider.closeSession(new StreamContext(
                                current, cancellation, terminationConsent, governance));
                    } catch (RuntimeException failure) {
                        streamOperationLocks.remove(streamKey, lock);
                        closingStreams.remove(streamKey);
                        throw new MediaStreamOutcomeUnknownException(
                                "Media stream provider close outcome is unknown", failure);
                    }
                }
                activeStreams.remove(streamKey);
                streamOperationLocks.remove(streamKey, lock);
                closingStreams.remove(streamKey);
                return current;
            }
            // OPEN sessions can be closed directly; durable stores intentionally do not permit
            // OPEN -> DRAINING. A connected session drains before its provider is closed.
            StreamSession closing = current.state() == StreamState.OPEN
                    || current.state() == StreamState.DRAINING
                    ? current
                    : streamStore.transition(current, StreamState.DRAINING);
            activeControl = activeStreams.get(streamKey);
            MediaStreamingProvider provider = activeControl == null
                    ? provider(current.providerId(), current.streamKind())
                    : activeControl.provider();
            MediaGovernanceContext governance = activeControl == null
                    ? governanceFromSession(current)
                    : activeControl.governance();
            ConsentDecision terminationConsent = provider.processingBoundary() == ProcessingBoundary.LOCAL
                    ? ConsentDecision.unverified()
                    : activeControl == null ? consentFromSession(current) : activeControl.consent();
            if (!streamStore.reserveProviderClose(closing)) {
                throw new MediaStreamOutcomeUnknownException(
                        "Media stream provider close was already reserved; its outcome is unknown", null);
            }
            activeStreams.remove(streamKey);
            Cancellation cancellation = activeControl == null ? new Cancellation() : activeControl.cancellation();
            cancellation.cancel();
            Optional<com.ghatana.media.runtime.MediaRuntimeContracts.StreamCloseAcknowledgement> acknowledgement = Optional.empty();
            try {
                var closeContext = new StreamContext(closing, cancellation, terminationConsent, governance);
                if (provider instanceof com.ghatana.media.runtime.MediaRuntimeContracts.AcknowledgingMediaStreamingProvider acknowledging) {
                    acknowledgement = acknowledging.closeSessionAcknowledged(closeContext);
                    if (acknowledgement.isPresent() && !acknowledgement.get().matches(closing)) {
                        throw new IllegalStateException("Media stream close acknowledgment does not match its reservation");
                    }
                } else {
                    provider.closeSession(closeContext);
                }
            } catch (RuntimeException failure) {
                MediaStreamOutcomeUnknownException unknown = new MediaStreamOutcomeUnknownException(
                        "Media stream provider close outcome is unknown", failure);
                try {
                    streamStore.transition(closing, StreamState.FAILED);
                    streamOperationLocks.remove(streamKey, lock);
                    closingStreams.remove(streamKey);
                } catch (RuntimeException persistenceFailure) {
                    unknown.addSuppressed(persistenceFailure);
                }
                throw unknown;
            }
            StreamSession closed;
            try {
                closed = acknowledgement.isPresent() && streamStore.supportsAcknowledgedStreamClose()
                        ? streamStore.closeAcknowledged(closing, acknowledgement.get())
                        : streamStore.supportsAtomicStreamClosedLifecycleEvent()
                        ? streamStore.closeWithLifecycleIntent(closing)
                        : streamStore.transition(closing, StreamState.CLOSED);
            } catch (RuntimeException persistenceFailure) {
                throw new MediaStreamOutcomeUnknownException(
                        "Media stream close could not be confirmed durably", persistenceFailure);
            }
            streamOperationLocks.remove(streamKey, lock);
            closingStreams.remove(streamKey);
            audit.info("MEDIA_STREAM_CLOSED tenantId={} sessionId={} lastSequence={} consentAuthority={}",
                    tenantId, sessionId, closed.lastSequence(), terminationConsent.authorityId());
            return closed;
        }
    }

    public StreamSession closeStream(
            String tenantId, String principalId, String sessionId, String token) {
        stream(tenantId, principalId, sessionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Media stream session not found: " + sessionId));
        return closeStream(tenantId, sessionId, token);
    }

    public Optional<StreamSession> stream(String tenantId, String sessionId) {
        ensureOpen();
        return streamStore.find(tenantId, sessionId);
    }

    public Optional<StreamSession> stream(String tenantId, String principalId, String sessionId) {
        return stream(tenantId, sessionId)
                .filter(value -> value.principalId().equals(principalId));
    }

    /** Wall-clock instant shared by stream lease checks and receipt timestamps. */
    Instant currentTime() {
        return clock.instant();
    }

    /** Reads an exact principal-scoped observation receipt; unsupported stores fail closed. */
    public Optional<StreamSessionReadSnapshot> readStreamStateSnapshot(
            String tenantId, String principalId, String sessionId) {
        ensureOpen();
        return streamStore.readStateSnapshot(tenantId, principalId, sessionId);
    }

    record StreamTerminalRecoveryView(long sequence, String attemptId, String frameOutcome,
            long receiptSessionVersion, long acknowledgementRevision, long currentSessionVersion,
            String sessionState, String sessionFinality, boolean leaseExpired) { }

    /** Current consent for receipt metadata, independently of the expired processing lease. */
    boolean terminalReceiptDisclosureAllowed(StreamSession observed) {
        ensureOpen();
        // As for source disclosure, verifiedStreamConsent owns the live readiness check.
        if (consentAuthority == null
                || config.productionLike() && !consentAuthority.productionEligible()) return false;
        try {
            var provider = provider(observed.providerId(), observed.streamKind());
            requireStreamSourceAdmission(provider);
            verifiedStreamConsent(observed.tenantId(), observed.principalId(), governanceFromSession(observed),
                    "stream:" + observed.streamKind().name(), provider);
        } catch (MediaCapabilityNotAdmittedException | IllegalStateException denied) {
            return false;
        }
        return stream(observed.tenantId(), observed.principalId(), observed.sessionId())
                .filter(observed::equals).isPresent();
    }

    boolean terminalReceiptMatches(StreamSession session, long sequence) {
        ensureOpen();
        return streamStore.readTerminalFrameReceipt(session, sequence).filter(r -> r.matches(session)).isPresent();
    }

    /** Inspect a recorded terminal frame without renewing a lease or calling the provider. */
    Optional<StreamTerminalRecoveryView> readTerminalFrameReceipt(
            String tenantId, String principalId, String sessionId, String token, long sequence) {
        ensureOpen();
        if (!streamConnectionTokenMatches(tenantId, sessionId, token)) throw new SecurityException("Invalid stream token");
        StreamSession session = stream(tenantId, principalId, sessionId)
                .orElseThrow(() -> new SecurityException("Stream unavailable"));
        if (!terminalReceiptDisclosureAllowed(session)) throw new SecurityException("Terminal receipt not authorized");
        var receipt = streamStore.readTerminalFrameReceipt(session, sequence);
        if (receipt.isEmpty() || !receipt.get().matches(session)) return Optional.empty();
        if (MediaGrpcCapture.configuredSession(session)) configuredCapture().inspectTerminal(this, session, sequence);
        // A receipt is meaningful only for the exact session generation read by the store.
        if (!stream(tenantId, principalId, sessionId).filter(session::equals).isPresent()
                || !streamConnectionTokenMatches(tenantId, sessionId, token)
                || !terminalReceiptDisclosureAllowed(session)) {
            throw new IllegalStateException("Stream changed during terminal receipt readback");
        }
        var observed = receipt.get();
        return Optional.of(new StreamTerminalRecoveryView(sequence, observed.attemptId(), observed.outcome().name(),
                observed.sessionVersion(), observed.acknowledgementRevision(), session.version(), session.state().name(),
                session.finality().name(), session.leaseExpiresAt() == null || !session.leaseExpiresAt().isAfter(clock.instant())));
    }

    boolean streamConnectionTokenMatches(String tenantId, String sessionId, String token) {
        ensureOpen();
        return token != null && !token.isBlank()
                && streamStore.tokenMatches(tenantId, sessionId, hash(token));
    }

    public MediaRuntimeConfig config() { return config; }

    /** Internal access for the source-defined canonical project-list route; absent means fail closed. */
    MediaSharedPolicyRuntime sharedPolicyRuntime() { return sharedPolicyRuntime; }

    /** Typed seam supplied to modality server compositions; it is this runtime, not a shadow store. */
    public MediaProcessingRuntimePort modalityPort() { return this; }

    /** A DEV speech stream may only use an explicitly configured, real local audio provider. */
    private MediaDevWhisperStreamProvider requireDevSpeechStreamProvider(String providerId) {
        if (!"dev".equalsIgnoreCase(config.profile()) || config.productionLike()
                || providerId == null || providerId.isBlank()
                || "local-stream-diagnostic".equalsIgnoreCase(providerId)) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "DEV_SPEECH_STREAM_PROVIDER");
        }
        MediaStreamingProvider selected;
        try {
            selected = provider(providerId, com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.AUDIO);
        } catch (IllegalStateException unavailable) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE, "DEV_SPEECH_STREAM_PROVIDER");
        }
        if (!(selected instanceof MediaDevWhisperStreamProvider whisper)
                || selected.processingBoundary() != ProcessingBoundary.LOCAL
                || selected.providerDataRetention() != com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE
                || consentAuthority == null || !consentAuthority.ready()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "DEV_SPEECH_STREAM_PROVIDER",
                    "a local no-retention provider and ready consent authority are required");
        }
        return whisper;
    }

    StreamSessionRegistration openDevSpeechStream(CanonicalStreamSessionOpenRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, String workspaceId) {
        var whisper = requireDevSpeechStreamProvider(request.sessionRequest().providerHint());
        if (request.sessionRequest().streamKind() != com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.AUDIO) {
            throw new IllegalArgumentException("DEV speech requires an audio stream");
        }
        var streamRequest = request.sessionRequest();
        if (!whisper.matchesModelBinding(streamRequest.metadata())) throw MediaDevSpeechStream.bindingUnavailable();
        if (!authenticated.tenantId().equals(streamRequest.tenantId())
                || !authenticated.principalId().equals(streamRequest.principalId())
                || workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new SecurityException("DEV speech stream requires the authenticated workspace");
        }
        return openStream(streamRequest, authenticated, provider(streamRequest.providerHint(), streamRequest.streamKind()),
                request.sourceRef(), request.sequenceStart(), workspaceId);
    }

    /** Recheck the current consent and token before disclosing DEV speech stream results. */
    boolean devSpeechStreamDisclosureAllowed(String tenant, String principal, String sessionId, String token) {
        try {
            var session = stream(tenant, principal, sessionId).orElse(null);
            if (session == null || !streamConnectionTokenMatches(tenant, sessionId, token)) return false;
            requireDevSpeechStreamProvider(session.providerId());
            boolean active = (session.state() == StreamState.CONNECTED || session.state() == StreamState.DEGRADED)
                    && session.leaseExpiresAt() != null && session.leaseExpiresAt().isAfter(clock.instant());
            boolean terminal = session.state() == StreamState.DRAINING && session.finality() == StreamFinality.NONE
                    || session.state() == StreamState.CLOSED && session.finality() == StreamFinality.FINAL_ACKNOWLEDGED;
            return (active || terminal) && terminalReceiptDisclosureAllowed(session);
        } catch (RuntimeException denied) { return false; }
    }

    CanonicalStreamFramePort devSpeechAudioStreamFramePort(
            String tenantId, String principalId, String sessionId, String connectionToken,
            String workspaceId, String language) {
        var session = stream(tenantId, principalId, sessionId)
                .orElseThrow(MediaDevSpeechStream::bindingUnavailable);
        var whisper = requireDevSpeechStreamProvider(session.providerId());
        if (!streamWorkspaceId(tenantId, principalId, sessionId).filter(workspaceId::equals).isPresent()
                || !language.equals(session.metadata().get(MediaDevWhisperStreamProvider.LANGUAGE_KEY))
                || !whisper.matchesModelBinding(session.metadata())
                || !streamConnectionTokenMatches(tenantId, sessionId, connectionToken)) {
            throw MediaDevSpeechStream.bindingUnavailable();
        }
        return audioStreamFramePort(tenantId, principalId, sessionId, connectionToken);
    }

    /** Local stream stores cannot retain speech checkpoints across a launcher restart. */
    boolean durableDevSpeechStreamStore() {
        return streamStore.durable();
    }

    /** Reconnects an idle DEV speech lease through the canonical token and consent checks. */
    void reconnectDevSpeechStream(String tenantId, String principalId, String sessionId, String token,
            String workspaceId) {
        var session = stream(tenantId, principalId, sessionId)
                .orElseThrow(MediaDevSpeechStream::bindingUnavailable);
        var whisper = requireDevSpeechStreamProvider(session.providerId());
        if (!streamWorkspaceId(tenantId, principalId, sessionId).filter(workspaceId::equals).isPresent()
                || !whisper.matchesModelBinding(session.metadata())) {
            throw MediaDevSpeechStream.bindingUnavailable();
        }
        connectStream(tenantId, principalId, sessionId, token);
    }

    /**
     * Creates a per-session audio helper adapter bound to this runtime's canonical stream store.
     * The captured principal and connection token are rechecked by the existing stream path.
     */
    public CanonicalStreamFramePort audioStreamFramePort(
            String tenantId, String principalId, String sessionId, String connectionToken) {
        ensureOpen();
        return new MediaRuntimeCanonicalStreamFramePort(
                this, tenantId, principalId, sessionId, connectionToken);
    }

    void configureGrpcCapture(Map<String, String> environment) {
        synchronized (artifactReadLifecycle) {
            ensureOpen();
            if (grpcCapture != null) throw new IllegalStateException("Capture peer already configured");
            grpcCapture = MediaGrpcCapture.compose(environment).orElse(null);
        }
    }

    MediaGrpcCapture configuredCapture() {
        ensureOpen();
        MediaGrpcCapture capture = grpcCapture;
        if (capture == null) throw new MediaGrpcCapture.Unavailable();
        return capture;
    }

    /** Pull one audio batch through the deployment-configured source and canonical writer. */
    public GrpcAudioSourceCapture.Result captureAudioSource(
            String tenantId, String principalId, String sessionId, String connectionToken) {
        return configuredCapture().audio(this, tenantId, principalId, sessionId, connectionToken);
    }

    /** Pull one video batch with native PTS through the same host-owned mTLS peer. */
    public com.ghatana.video.streaming.GrpcVideoSourceCapture.Result captureVideoSource(
            String tenantId, String principalId, String sessionId, String connectionToken) {
        return configuredCapture().video(this, tenantId, principalId, sessionId, connectionToken);
    }

    /**
     * Captures one bounded batch from a trusted authenticated gRPC source into the current canonical
     * audio session. Session identity, source binding, purpose, sequence start, and clock label are
     * taken from the token-bound Media session; the source client must still authorize the exact
     * source version on every readback. This does not qualify clock provenance or create rights.
     */
    public GrpcAudioSourceCapture.Result captureAudioSource(
            String tenantId,
            String principalId,
            String sessionId,
            String connectionToken,
            String trustedSourceVersion,
            GrpcAudioSourceCapture.AuthenticatedGrpcSource authenticatedSource) {
        ensureOpen();
        return MediaRuntimeGrpcAudioSourceCapture.bind(
                this, tenantId, principalId, sessionId, connectionToken,
                trustedSourceVersion, authenticatedSource).capture();
    }

    /**
     * Creates a per-session video adapter over the same canonical stream store,
     * lease fence, consent readback, and durable ACK cursor as audio.
     */
    public CanonicalVideoStreamFramePort videoStreamFramePort(
            String tenantId, String principalId, String sessionId, String connectionToken) {
        ensureOpen();
        return new MediaRuntimeCanonicalVideoStreamFramePort(
                this, tenantId, principalId, sessionId, connectionToken);
    }

    /** Capture video using the same token, lease, durable cursor and finality fences as audio. */
    public com.ghatana.video.streaming.GrpcVideoSourceCapture.Result captureVideoSource(
            String tenantId, String principalId, String sessionId, String connectionToken,
            String trustedSourceVersion,
            com.ghatana.video.streaming.GrpcVideoSourceCapture.AuthenticatedGrpcSource authenticatedSource) {
        var port = videoStreamFramePort(tenantId, principalId, sessionId, connectionToken);
        var binding = port.currentBinding(tenantId, sessionId, principalId)
                .orElseThrow(() -> new IllegalStateException("Canonical video session unavailable"));
        if (binding.sourceRef() == null || binding.clockDomainRef() == null) {
            throw new IllegalStateException("Video session requires an exact source and clock domain");
        }
        if (binding.sourceVersion() != null && !binding.sourceVersion().equals(trustedSourceVersion)) {
            throw new SecurityException("Video source version contradicts canonical checkpoint");
        }
        var request = new com.ghatana.video.streaming.GrpcVideoSourceCapture.Request(
                tenantId, sessionId, principalId, binding.purposeRef(), trustedSourceVersion,
                binding.sourceRef(), binding.sequenceStart(), binding.clockDomainRef());
        return new com.ghatana.video.streaming.GrpcVideoSourceCapture(port, authenticatedSource).capture(request);
    }

    boolean supportsPerFrameModalityCheckpoint() {
        return streamStore.supportsPerFrameModalityCheckpoint();
    }

    StreamFrameModality frameModalityForSession(
            String tenantId, String principalId, String sessionId, StreamFrameModality modality) {
        StreamSession session = stream(tenantId, principalId, sessionId).orElse(null);
        if (session == null) throw new StreamBindingConflictException();
        return session.streamKind() == MediaRuntimeContracts.StreamKind.MULTIMODAL
                ? Objects.requireNonNull(modality, "modality") : null;
    }

    public List<String> providerIds() {
        ensureOpen();
        return processingProviders.stream().map(MediaProcessingProvider::providerId).sorted().toList();
    }

    public List<String> streamingProviderIds() {
        ensureOpen();
        return streamingProviders.stream().map(MediaStreamingProvider::providerId).sorted().toList();
    }

    public List<MediaModalityContracts.CapabilityProfile> capabilityProfiles() {
        ensureOpen();
        return processingProviders.stream()
                .filter(MediaProcessingProvider::ready)
                .sorted(Comparator.comparing(provider -> canonical(provider.providerId())))
                .flatMap(provider -> provider.capabilityProfiles().stream())
                .sorted(Comparator
                        .comparing(MediaModalityContracts.CapabilityProfile::providerId)
                        .thenComparing(profile -> profile.modality().name()))
                .toList();
    }

    public boolean ready() {
        return readiness().ready();
    }

    boolean readyForRequest() {
        return !closed.get() && requestReadiness.ready();
    }

    boolean coreExecutionReady() {
        return readiness().coreExecutionReady();
    }

    boolean fullProductReady() {
        return readiness().fullProductReady();
    }

    static void requireCoreExecutionReadiness(MediaRuntime runtime) {
        java.util.Objects.requireNonNull(runtime, "runtime");
        if (!runtime.coreExecutionReady()) {
            throw new IllegalStateException("Media Runtime core dependencies are not ready: "
                    + runtime.readinessSnapshot());
        }
    }

    MediaNativeLifecycleFeedService nativeLifecycleFeed() { return nativeLifecycleFeed; }

    MediaNativeLifecycleSubscriberService nativeLifecycleSubscriber() {
        return nativeLifecycleFeed.subscriber();
    }

    private void configureNativeLifecycleSubscriber(Map<String, String> environment) {
        MediaNativeLifecycleSubscriberWorker.compose(environment, nativeLifecycleFeed,
                nativeLifecycleSubscriber(), AuthGatewayClient.getInstance()).ifPresent(worker -> {
                    nativeLifecycleSubscriberWorker = worker;
                    worker.start(failure -> {
                        String failureKind = failure instanceof com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException feedFailure
                                ? feedFailure.failure().name() : failure.getClass().getSimpleName();
                        audit.error("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CYCLE_FAILED failureKind={}", failureKind);
                    });
                });
    }

    boolean recorderSourcePolicyReady() {
        return !closed.get() && !config.productionLike() && sourceAuthorizationAuthority != null
                && safeReady(sourceAuthorizationAuthority::ready);
    }

    com.ghatana.media.production.timeline.ProjectTimelineEngine.CurrentRegisteredCreditAuthority recorderCreditOwner(
            MediaDevRecorderSourceOwnerProvider.RegisteredCredits owner, AuthenticatedPrincipal authenticated) {
        return (use, reader, revision, timeline, clip) -> authenticated.tenantId().equals(reader.tenantId())
                && authenticated.principalId().equals(reader.principalId())
                && owner.registrationRequest(authenticated, revision, timeline, clip)
                        .filter(request -> MediaCanonicalRecorderRenderPlanResolver.registeredCreditAuthority(
                                artifactStore, request, (phase, ignored, exact, observedAt) ->
                                        owner.permits(phase, authenticated, exact,
                                                clip, new MediaArtifactVersionReference(clip.source().artifactId(),
                                                        clip.source().artifactVersionId()), observedAt))
                                .allows(use, reader, revision, timeline, clip))
                        .isPresent();
    }

    MediaRecorderFileNarrationAuthority recorderNarrationOwner(MediaDevRecorderSourceOwnerProvider.FileNarration owner) {
        MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval approval =
                new MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval() {
                    @Override public boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId,
                            String revisionId, String timelineVersion, String purpose,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip clip,
                            MediaArtifact script, MediaArtifact audio, Instant observedAt) {
                        return owner.permits(actor, workspaceId, projectId, revisionId, timelineVersion, purpose,
                                clip, script, audio, observedAt);
                    }

                    @Override public boolean permitsCurrentSourceRights(AuthenticatedPrincipal actor, String workspaceId,
                            String projectId, String revisionId, String timelineVersion, String purpose,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip clip,
                            MediaArtifact script, MediaArtifact audio, Instant observedAt) {
                        return owner.permitsCurrentSourceRights(actor, workspaceId, projectId, revisionId,
                                timelineVersion, purpose, clip, script, audio, observedAt);
                    }
                };
        return new MediaRecorderFileNarrationAuthority(artifactStore, approval, owner::startWithPermit);
    }

    /**
     * Returns the dependency-level readiness decision used by {@link #ready()} and HTTP probes.
     * Probe failures are represented as not-ready reasons so health checks fail closed instead of
     * throwing out of the readiness endpoint.
     */
    public Map<String, Object> readinessSnapshot() {
        ensureOpen();
        return readiness().snapshot();
    }

    public Map<String, Object> healthSnapshot() {
        ensureOpen();
        Readiness readiness = readiness();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("status", readiness.ready() ? "UP" : "DOWN");
        snapshot.put("coreExecutionReady", readiness.coreExecutionReady());
        snapshot.put("fullProductReady", readiness.fullProductReady());
        snapshot.put("fullProductStatus", readiness.fullProductReady() ? "READY" : "NOT_READY");
        snapshot.put("readiness", readiness.snapshot());
        snapshot.put("profile", config.profile());
        MediaSpeechGrpcServer speechGrpc = devSpeechGrpc;
        if (speechGrpc != null) {
            snapshot.put("devSpeechGrpc", Map.of("scope", "LISTENER_STATE_ONLY", "running", speechGrpc.running()));
        }
        snapshot.put("artifactStoreId", artifactStore.storeId());
        snapshot.put("artifactStoreDurable", artifactStore.durable());
        snapshot.put("jobStoreId", jobStore.storeId());
        snapshot.put("jobStoreDurable", jobStore.durable());
        snapshot.put("streamStoreId", streamStore.storeId());
        snapshot.put("streamStoreDurable", streamStore.durable());
        snapshot.put("providerIds", providerIds());
        snapshot.put("streamingProviderIds", streamingProviderIds());
        snapshot.put("providerHealth", processingProviders.stream().map(MediaRuntime::healthMap).toList());
        snapshot.put("streamingProviderHealth", streamingProviders.stream().map(MediaRuntime::healthMap).toList());
        snapshot.put("consentAuthorityId", consentAuthority == null ? "not-required" : consentAuthority.authorityId());
        snapshot.put("consentAuthorityReady", consentAuthority == null || safeReady(consentAuthority::ready));
        snapshot.put("semanticRedactionProviderId", semanticRedaction.providerId());
        snapshot.put("semanticRedactionReady", semanticRedaction.available());
        snapshot.put("lifecyclePublisherId", lifecyclePublisher.publisherId());
        snapshot.put("lifecyclePublisherReady", safeReady(lifecyclePublisher::ready));
        snapshot.put("activeJobs", activeJobs.size());
        snapshot.put("activeStreams", activeStreams.size());
        snapshot.put("availableJobPermits", concurrency.availablePermits());
        snapshot.put("metadataIntegration", "data-cloud-capability");
        snapshot.put("genericModelIntegration", "ai-inference-capability");
        return Map.copyOf(snapshot);
    }

    /** Prometheus scrape used by the established HTTP /metrics route. */
    public String prometheusMetrics() {
        return prometheusMetrics("text/plain; version=0.0.4; charset=utf-8");
    }

    /** Register the optional listener's bounded transport-state metric without probing providers. */
    void observeDevSpeechGrpc(MediaSpeechGrpcServer server) {
        if (server == null) return;
        devSpeechGrpc = server;
        io.micrometer.core.instrument.Gauge.builder("media.dev.speech.grpc.transport.running", server,
                listener -> listener.running() ? 1.0 : 0.0)
                .description("Whether the optional DEV speech gRPC listener is running")
                .register(metricsRegistry);
    }

    /** Prometheus or OpenMetrics exposition from this runtime's registry. */
    public String prometheusMetrics(String contentType) {
        ensureOpen();
        refreshEventPlaneBridgeMetric();
        refreshWorkflowGauges();
        return metricsRegistry.scrape(contentType);
    }

    private void refreshEventPlaneBridgeMetric() {
        MediaWorkflowMetrics.BridgeStatus status;
        if (lifecyclePublisher instanceof MediaLifecyclePublisher publisher) {
            status = switch (publisher.bridgeStatus()) {
                case DISABLED -> MediaWorkflowMetrics.BridgeStatus.DISABLED;
                case NOT_CONFIGURED -> MediaWorkflowMetrics.BridgeStatus.NOT_CONFIGURED;
                case NOT_ADMITTED -> MediaWorkflowMetrics.BridgeStatus.NOT_ADMITTED;
                case READY -> MediaWorkflowMetrics.BridgeStatus.READY;
                case DEGRADED -> MediaWorkflowMetrics.BridgeStatus.DEGRADED;
            };
        } else {
            status = safeReady(lifecyclePublisher::ready)
                    ? MediaWorkflowMetrics.BridgeStatus.READY : MediaWorkflowMetrics.BridgeStatus.DISABLED;
        }
        workflowMetrics.setEventPlaneBridgeStatus(status);
    }

    /** Bounded admission and outcome metrics for the DEV_ONLY render, creative-output and export lanes. */
    MediaDevRenderAdmission devAdmission() {
        return devAdmission;
    }

    /** The runtime's bounded-label metrics, shared by the DEV_ONLY provider catalog and outage counters. */
    MediaWorkflowMetrics workflowMetrics() {
        return workflowMetrics;
    }

    /** The same server-owned authority and clock used at the STT effect boundary. */
    com.ghatana.media.runtime.MediaSttLanguageQualification.Registry sttLanguageQualifications() {
        return sttLanguageQualifications;
    }

    Clock qualificationClock() {
        return clock;
    }

    void recordHttpRequest() {
        workflowMetrics.recordRequest();
    }

    void recordDeniedRequest() {
        workflowMetrics.record(MediaWorkflowMetrics.Event.DENIED);
    }

    io.micrometer.core.instrument.Timer.Sample startWorkflowStage() {
        return workflowMetrics.startTimer();
    }

    void stopWorkflowStage(
            io.micrometer.core.instrument.Timer.Sample sample, MediaWorkflowMetrics.Stage stage) {
        workflowMetrics.stopTimer(sample, stage);
    }

    private void refreshWorkflowGauges() {
        Instant observedAt = Instant.now();
        // Serialize capability snapshots without holding the runtime lifecycle lock.
        synchronized (workflowMetrics) {
            refreshProviderProfileMetrics();
        }
        try {
            long queueDepth = jobStore.countByStatus(JobStatus.ACCEPTED);
            long unknownBacklog = jobStore.countByStatus(JobStatus.OUTCOME_UNKNOWN);
            long overdueLeases = jobStore.countOverdueLeases(observedAt);
            workflowMetrics.setQueueDepth(queueDepth);
            workflowMetrics.setUnknownBacklog(unknownBacklog);
            workflowMetrics.setOverdueLeases(overdueLeases);
            workflowMetrics.setAggregateStoreQueriesSupported(true);
        } catch (UnsupportedOperationException unsupported) {
            workflowMetrics.setAggregateStoreQueriesSupported(false);
        } catch (RuntimeException storeFailure) {
            workflowMetrics.setAggregateStoreQueriesSupported(false);
            log.warn("Media workflow metrics gauge refresh failed (type={})",
                    storeFailure.getClass().getSimpleName());
        }

        refreshWorkflowOutboxGauge(observedAt);
    }

    /** Poll only provider-declared modality profiles; absent measured quality remains absent. */
    private void refreshProviderProfileMetrics() {
        for (MediaProcessingProvider provider : processingProviders) {
            // Capture poll start, not completion: a slow failure must not invalidate
            // a newer snapshot published by a later refresh cycle.
            Instant pollStartedAt = Instant.now();
            final List<MediaModalityContracts.CapabilityProfile> profiles;
            try {
                profiles = provider.capabilityProfiles();
            } catch (RuntimeException failure) {
                String providerId = safeText(provider::providerId, "unknown");
                if (!providerId.equals("unknown")) {
                    workflowMetrics.markProviderProfileObservationUnknown(providerId, pollStartedAt);
                }
                log.warn("Media provider profile poll failed provider={} failureType={}",
                        providerId, failure.getClass().getSimpleName());
                continue;
            }
            String providerId = safeText(provider::providerId, "unknown");
            String providerVersion = safeText(provider::providerVersion, "unknown");
            if (profiles == null || profiles.isEmpty()) {
                if (!providerId.equals("unknown")) {
                    workflowMetrics.markProviderProfileObservationUnknown(providerId, pollStartedAt);
                }
                log.warn("Media provider profile poll returned no snapshot provider={}", providerId);
                continue;
            }
            boolean profileIdentityMismatch = profiles.stream().anyMatch(profile -> profile == null
                    || !providerId.equals(profile.providerId())
                    || !providerVersion.equals(profile.providerVersion()));
            if (profileIdentityMismatch) {
                if (!providerId.equals("unknown")) {
                    workflowMetrics.markProviderProfileObservationUnknown(providerId, pollStartedAt);
                }
                log.warn("Media provider profile poll returned a mismatched identity provider={}",
                        providerId);
                continue;
            }
            Set<MediaWorkflowMetrics.ProviderModel> present = new java.util.HashSet<>();
            for (MediaModalityContracts.CapabilityProfile profile : profiles) {
                if (profile.modelVersions().isEmpty()) continue;
                MediaWorkflowMetrics.Modality modality = switch (profile.modality()) {
                    case SPEECH_TO_TEXT -> MediaWorkflowMetrics.Modality.STT;
                    case TEXT_TO_SPEECH -> MediaWorkflowMetrics.Modality.TTS;
                    case VISION -> MediaWorkflowMetrics.Modality.VISION;
                    case MULTIMODAL -> MediaWorkflowMetrics.Modality.MULTIMODAL;
                    case TRANSCODE -> null;
                    case RENDER -> null;
                };
                if (modality == null) continue;
                var readiness = switch (profile.health().status()) {
                    case HEALTHY -> MediaWorkflowMetrics.ProviderReadiness.HEALTHY;
                    case DEGRADED -> MediaWorkflowMetrics.ProviderReadiness.DEGRADED;
                    case UNAVAILABLE -> MediaWorkflowMetrics.ProviderReadiness.UNAVAILABLE;
                };
                for (String modelRevision : profile.modelVersions()) {
                    present.add(new MediaWorkflowMetrics.ProviderModel(modality, profile.providerVersion(),
                            profile.modality().name().toLowerCase(java.util.Locale.ROOT), modelRevision));
                    try {
                        // Only the owning provider can supply a measured, source-linked
                        // observation for this exact model. Missing, stale or mismatched
                        // quality stays NaN; provider readiness is never quality proof.
                        java.time.Instant qualityObservedAt = null;
                        try {
                            var measured = provider.qualityObservation(profile.modality(), modelRevision);
                            if (measured != null && measured.isPresent()) {
                                var observation = measured.orElseThrow();
                                if (!observation.providerId().equals(profile.providerId())
                                        || !observation.providerVersion().equals(profile.providerVersion())
                                        || observation.modality() != profile.modality()
                                        || !observation.modelRevision().equals(modelRevision)
                                        || observation.measuredAt().isAfter(profile.health().checkedAt())) {
                                    throw new IllegalArgumentException(
                                            "provider quality source does not match its observed profile");
                                }
                                qualityObservedAt = observation.measuredAt();
                            }
                        } catch (RuntimeException invalidQuality) {
                            log.warn("Media provider quality unavailable provider={} modality={} cause={}",
                                    safeValue(profile.providerId(), "unknown"),
                                    profile.modality().name(), invalidQuality.getClass().getSimpleName());
                        }
                        recordProviderQualitySeries(provider, profile, modelRevision, modality);
                        workflowMetrics.recordProviderProfile(modality,
                                new MediaWorkflowMetrics.ProviderProfileObservation(
                                        profile.providerId(), profile.providerVersion(),
                                        profile.modality().name().toLowerCase(java.util.Locale.ROOT),
                                        modelRevision, readiness, profile.health().checkedAt(),
                                        qualityObservedAt));
                    } catch (IllegalArgumentException invalidMetricIdentity) {
                        log.warn("Media provider profile omitted from metrics provider={} modality={} reason={}",
                                safeValue(profile.providerId(), "unknown"), profile.modality().name(),
                                invalidMetricIdentity.getMessage());
                    }
                }
            }
            // A successful nonempty snapshot can still withdraw one model while retaining others.
            // Clear only omitted models, including their measured quality rows.
            workflowMetrics.markMissingProviderModels(providerId, present, pollStartedAt);
        }
    }

    /**
     * Export the provider's verified measured-quality rows for one model revision.
     * Every row is independently identity-checked; a batch with any mismatched or
     * ambiguous row is dropped entirely rather than exporting partial evidence.
     * Absent or invalid quality leaves the series NaN.
     */
    private void recordProviderQualitySeries(
            MediaProcessingProvider provider,
            MediaModalityContracts.CapabilityProfile profile,
            String modelRevision,
            MediaWorkflowMetrics.Modality modality) {
        java.util.List<MediaWorkflowMetrics.ProviderQualitySeriesSample> samples =
                java.util.List.of();
        try {
            var rows = provider.qualityObservations(profile.modality(), modelRevision);
            if (rows != null && !rows.isEmpty()) {
                var checked = new java.util.ArrayList<MediaWorkflowMetrics.ProviderQualitySeriesSample>(
                        rows.size());
                var seriesKeys = new java.util.HashSet<String>(rows.size());
                for (var row : rows) {
                    if (row == null
                            || !row.providerId().equals(profile.providerId())
                            || !row.providerVersion().equals(profile.providerVersion())
                            || row.modality() != profile.modality()
                            || !row.modelRevision().equals(modelRevision)
                            || row.measuredAt().isAfter(profile.health().checkedAt())) {
                        throw new IllegalArgumentException(
                                "provider quality series does not match its observed profile");
                    }
                    String locale = row.locale().isEmpty() ? "aggregate" : row.locale();
                    String metric = row.metric().name().toLowerCase(java.util.Locale.ROOT);
                    if (!seriesKeys.add(locale + "|" + metric + "|"
                            + row.scope().name().toLowerCase(java.util.Locale.ROOT))) {
                        throw new IllegalArgumentException(
                                "provider quality series contains an ambiguous duplicate row");
                    }
                    checked.add(new MediaWorkflowMetrics.ProviderQualitySeriesSample(
                            locale, metric, row.measuredValue(), row.measuredAt(),
                            row.scope().name().toLowerCase(java.util.Locale.ROOT)));
                }
                samples = checked;
            }
        } catch (RuntimeException invalidQuality) {
            log.warn("Media provider quality series unavailable provider={} modality={} cause={}",
                    safeValue(profile.providerId(), "unknown"),
                    profile.modality().name(), invalidQuality.getClass().getSimpleName());
        }
        try {
            workflowMetrics.recordProviderQualitySeries(modality, profile.providerId(),
                    profile.providerVersion(), modelRevision, profile.health().checkedAt(), samples);
        } catch (RuntimeException metricFailure) {
            log.warn("Media provider quality series export failed provider={} modality={} cause={}",
                    safeValue(profile.providerId(), "unknown"),
                    profile.modality().name(), metricFailure.getClass().getSimpleName());
        }
    }

    private void refreshWorkflowOutboxGauge(Instant observedAt) {
        try {
            if (lifecycleOutboxSources.isEmpty()) {
                throw new UnsupportedOperationException("No durable outbox metric source is configured");
            }
            long overdueClaims = 0;
            long unknownOutcomes = 0;
            boolean unknownOutcomesSupported = true;
            for (MediaLifecycleOutboxSource source : lifecycleOutboxSources) {
                MediaLifecycleOutboxSource.MetricsSnapshot snapshot = source.metricsSnapshot(observedAt);
                overdueClaims = Math.addExact(overdueClaims, snapshot.overdueClaims());
                if (snapshot.unknownOutcomesSupported()) {
                    unknownOutcomes = Math.addExact(unknownOutcomes, snapshot.unknownOutcomes());
                } else {
                    unknownOutcomesSupported = false;
                }
            }
            workflowMetrics.setOverdueOutboxClaims(overdueClaims);
            workflowMetrics.setOutboxStoreQueriesSupported(true);
            if (unknownOutcomesSupported) {
                workflowMetrics.setUnknownOutboxOutcomes(unknownOutcomes);
                workflowMetrics.setUnknownOutboxQueriesSupported(true);
            } else {
                workflowMetrics.setUnknownOutboxQueriesSupported(false);
            }
        } catch (UnsupportedOperationException unsupported) {
            workflowMetrics.setOutboxStoreQueriesSupported(false);
            workflowMetrics.setUnknownOutboxQueriesSupported(false);
        } catch (RuntimeException storeFailure) {
            workflowMetrics.setOutboxStoreQueriesSupported(false);
            workflowMetrics.setUnknownOutboxQueriesSupported(false);
            log.warn("Media workflow outbox metrics gauge refresh failed (type={})",
                    storeFailure.getClass().getSimpleName());
        }
    }

    private static Map<String, Object> healthMap(MediaProcessingProvider provider) {
        try {
            var health = provider.health();
            return healthMap(health.providerId(), health.providerVersion(), health.status().name(),
                    health.degradationPolicy().name(), health.reason());
        } catch (RuntimeException failure) {
            return healthMap(safeText(() -> provider.providerId(), "unknown"), "unknown", "UNAVAILABLE",
                    "FAIL_CLOSED", "health probe failed: " + failure.getClass().getSimpleName());
        }
    }

    private static Map<String, Object> healthMap(MediaStreamingProvider provider) {
        try {
            var health = provider.health();
            return healthMap(health.providerId(), health.providerVersion(), health.status().name(),
                    health.degradationPolicy().name(), health.reason());
        } catch (RuntimeException failure) {
            return healthMap(safeText(() -> provider.providerId(), "unknown"), "unknown", "UNAVAILABLE",
                    "FAIL_CLOSED", "health probe failed: " + failure.getClass().getSimpleName());
        }
    }

    private static Map<String, Object> healthMap(
            String providerId, String providerVersion, String status, String degradationPolicy, String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("providerId", safeValue(providerId, "unknown"));
        result.put("providerVersion", safeValue(providerVersion, "unknown"));
        result.put("status", safeValue(status, "UNAVAILABLE"));
        result.put("degradationPolicy", safeValue(degradationPolicy, "FAIL_CLOSED"));
        result.put("reason", safeValue(reason, ""));
        return Map.copyOf(result);
    }

    private Readiness readiness() {
        refreshEventPlaneBridgeMetric();
        List<String> reasons = new ArrayList<>();
        Map<String, Object> components = new LinkedHashMap<>();
        boolean runtimeReady = !closed.get();
        components.put("runtime", component(runtimeReady, runtimeReady, false,
                runtimeReady ? "" : "runtime is closed"));
        if (!runtimeReady) reasons.add("runtime is closed");

        boolean artifactReady = safeReady(artifactStore::ready);
        boolean artifactDurable = safeBoolean(artifactStore::durable);
        boolean artifactEligible = safeBoolean(artifactStore::productionEligible);
        boolean artifactUsable = artifactReady
                && (!config.productionLike() || artifactDurable && artifactEligible);
        components.put("artifactStore", componentStatus(
                artifactUsable, artifactReady, artifactDurable, artifactEligible,
                config.productionLike(), "artifact store"));
        addStoreReason(reasons, artifactUsable, artifactReady, artifactDurable, artifactEligible,
                config.productionLike(), "artifact store");

        boolean jobReady = safeReady(jobStore::ready);
        boolean jobDurable = safeBoolean(jobStore::durable);
        boolean jobEligible = safeBoolean(jobStore::productionEligible);
        boolean jobUsable = jobReady && (!config.productionLike() || jobDurable && jobEligible);
        components.put("jobStore", componentStatus(
                jobUsable, jobReady, jobDurable, jobEligible,
                config.productionLike(), "job store"));
        addStoreReason(reasons, jobUsable, jobReady, jobDurable, jobEligible,
                config.productionLike(), "job store");

        boolean streamReady = safeReady(streamStore::ready);
        boolean streamDurable = safeBoolean(streamStore::durable);
        boolean streamEligible = safeBoolean(streamStore::productionEligible);
        boolean streamUsable = streamReady
                && (!config.productionLike() || streamDurable && streamEligible);
        components.put("streamStore", componentStatus(
                streamUsable, streamReady, streamDurable, streamEligible,
                config.productionLike(), "stream store"));
        addStoreReason(reasons, streamUsable, streamReady, streamDurable, streamEligible,
                config.productionLike(), "stream store");

        List<Map<String, Object>> processingStatus = new ArrayList<>();
        boolean processingAvailable = false;
        boolean externalProcessingRequired = false;
        for (MediaProcessingProvider provider : processingProviders) {
            boolean providerReady = safeReady(provider::ready);
            boolean providerEligible = safeBoolean(provider::productionEligible);
            Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType> capabilities = safeCapabilities(
                    provider::capabilities);
            ProcessingBoundary boundary = safeBoundary(provider::processingBoundary);
            boolean usable = providerReady && !capabilities.isEmpty() && boundary != null
                    && (!config.productionLike() || providerEligible);
            String reason = providerReason(
                    usable, providerReady, capabilities.isEmpty(), boundary == null,
                    providerEligible, config.productionLike(), "processing provider");
            if (usable) {
                try {
                    provider.verifyReady();
                } catch (RuntimeException failure) {
                    usable = false;
                    reason = "verification failed: " + failure.getClass().getSimpleName();
                }
            }
            processingStatus.add(providerStatus(
                    safeText(provider::providerId, "unknown"), providerReady, usable,
                    providerEligible, capabilities, boundary, reason));
            if (usable) {
                processingAvailable = true;
                externalProcessingRequired |= boundary == ProcessingBoundary.EXTERNAL;
            } else if (!reason.isBlank()) {
                reasons.add(safeText(provider::providerId, "unknown") + ": " + reason);
            }
        }
        components.put("processingProviders", List.copyOf(processingStatus));
        if (!processingAvailable) reasons.add("no usable Media processing provider is ready");

        List<Map<String, Object>> streamingStatus = new ArrayList<>();
        boolean streamingAvailable = false;
        for (MediaStreamingProvider provider : streamingProviders) {
            boolean providerReady = safeReady(provider::ready);
            boolean providerEligible = safeBoolean(provider::productionEligible);
            Set<com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind> capabilities = safeStreamCapabilities(
                    provider::capabilities);
            ProcessingBoundary boundary = safeBoundary(provider::processingBoundary);
            boolean usable = providerReady && !capabilities.isEmpty() && boundary != null
                    && (!config.productionLike() || providerEligible);
            String reason = providerReason(
                    usable, providerReady, capabilities.isEmpty(), boundary == null,
                    providerEligible, config.productionLike(), "streaming provider");
            if (usable) {
                try {
                    provider.verifyReady();
                } catch (RuntimeException failure) {
                    usable = false;
                    reason = "verification failed: " + failure.getClass().getSimpleName();
                }
            }
            streamingStatus.add(providerStatus(
                    safeText(provider::providerId, "unknown"), providerReady, usable,
                    providerEligible, capabilities, boundary, reason));
            if (usable) {
                streamingAvailable = true;
                externalProcessingRequired |= boundary == ProcessingBoundary.EXTERNAL;
            } else if (!reason.isBlank()) {
                reasons.add(safeText(provider::providerId, "unknown") + ": " + reason);
            }
        }
        components.put("streamingProviders", List.copyOf(streamingStatus));
        if (!streamingAvailable) reasons.add("no usable Media streaming provider is ready");

        boolean consentReady = !externalProcessingRequired
                || consentAuthority != null && safeReady(consentAuthority::ready);
        boolean consentEligible = consentAuthority != null && safeBoolean(consentAuthority::productionEligible);
        Map<String, Object> consentStatus = new LinkedHashMap<>();
        consentStatus.put("required", externalProcessingRequired);
        consentStatus.put("configured", consentAuthority != null);
        consentStatus.put("ready", consentAuthority == null ? !externalProcessingRequired : safeReady(consentAuthority::ready));
        consentStatus.put("productionEligible", consentEligible);
        components.put("consentAuthority", Map.copyOf(consentStatus));
        if (externalProcessingRequired && !consentReady) {
            reasons.add("external Media processing requires a ready consent authority");
        }
        if (config.productionLike() && externalProcessingRequired && !consentEligible) {
            reasons.add("consent authority is not production eligible");
        }

        boolean persistentHost = artifactDurable || jobDurable || streamDurable;
        boolean nativeWriteCapabilitiesReady = nativeLifecyclePersistenceCapabilitiesReady(
                artifactDurable, jobDurable, streamDurable);
        boolean nativeFeedStoreReady = nativeLifecycleFeed.storeReady();
        boolean nativePolicyEngineReady = nativeLifecycleFeed.policyEngineReady();
        boolean workspaceAuthorizationReady = nativeLifecycleFeed.workspaceAuthorizationReady();
        boolean nativeFeedReady = nativeLifecycleFeed.ready();
        boolean nativeLifecycleReady = !persistentHost
                || nativeWriteCapabilitiesReady && nativeFeedReady;
        Map<String, Object> nativeLifecycleStatus = new LinkedHashMap<>();
        nativeLifecycleStatus.put("required", persistentHost);
        nativeLifecycleStatus.put("writeCapabilitiesReady", nativeWriteCapabilitiesReady);
        nativeLifecycleStatus.put("feedStoreReady", nativeFeedStoreReady);
        nativeLifecycleStatus.put("policyEngineReady", nativePolicyEngineReady);
        nativeLifecycleStatus.put("workspaceAuthorizationReady", workspaceAuthorizationReady);
        nativeLifecycleStatus.put("feedAndPolicyReady", nativeFeedReady);
        nativeLifecycleStatus.put("ready", nativeLifecycleReady);
        nativeLifecycleStatus.put("productionEligible", false);
        components.put("nativeLifecycle", Map.copyOf(nativeLifecycleStatus));
        if (persistentHost && !nativeWriteCapabilitiesReady) {
            reasons.add("persistent Media stores lack an existing atomic native lifecycle write capability");
        }
        if (persistentHost && !nativeFeedReady) {
            reasons.add("persistent Media product readiness requires the native lifecycle store, policy, and workspace authorization");
        }

        boolean lifecycleReady = safeReady(lifecyclePublisher::ready);
        boolean lifecycleEligible = safeBoolean(lifecyclePublisher::productionEligible);
        String bridgeStatus = lifecyclePublisher instanceof MediaLifecyclePublisher publisher
                ? publisher.bridgeStatus().name()
                : lifecycleReady ? MediaLifecyclePublisher.BridgeStatus.READY.name()
                        : MediaLifecyclePublisher.BridgeStatus.DISABLED.name();
        components.put("eventPlaneBridge", Map.of(
                "status", bridgeStatus,
                "configured", lifecycleReady,
                "productionEligible", lifecycleEligible,
                "requiredForCoreReadiness", false));
        // Retain the legacy component key for dashboards, but never make the optional bridge
        // a prerequisite for Media's core readiness.
        components.put("lifecyclePublisher", component(
                lifecycleReady, lifecycleReady, lifecycleEligible,
                lifecycleReady ? "" : "optional Event Plane bridge is not configured or admitted"));

        boolean coreExecutionReady = runtimeReady && artifactUsable && jobUsable && streamUsable
                && processingAvailable && streamingAvailable && consentReady
                && (!persistentHost || nativeWriteCapabilitiesReady);
        boolean fullProductReady = coreExecutionReady && nativeLifecycleReady;
        boolean startupReady = config.isolatedDevelopmentExecution()
                ? coreExecutionReady : fullProductReady;
        components.put("runtimeReadiness", Map.of(
                "mode", config.isolatedDevelopmentExecution() ? "ISOLATED_DEVELOPMENT" : "FULL_PRODUCT",
                "coreExecutionReady", coreExecutionReady,
                "fullProductReady", fullProductReady,
                "startupReady", startupReady));
        return new Readiness(startupReady, coreExecutionReady, fullProductReady, components, reasons);
    }

    private boolean nativeLifecyclePersistenceCapabilitiesReady(
            boolean artifactDurable, boolean jobDurable, boolean streamDurable) {
        if (artifactDurable && (!safeBoolean(artifactStore::supportsAtomicUploadStartedLifecycleEvent)
                || !safeBoolean(artifactStore::supportsAtomicArtifactCompletedLifecycleEvent))) return false;
        if (jobDurable && (!safeBoolean(jobStore::supportsAtomicAcceptedLifecycleEvent)
                || !safeBoolean(jobStore::supportsAtomicCancellationRequestLifecycleIntent))) return false;
        return !streamDurable || safeBoolean(streamStore::supportsAtomicStreamOpenedLifecycleEvent)
                && safeBoolean(streamStore::supportsAtomicStreamClosedLifecycleEvent);
    }

    private static Map<String, Object> component(
            boolean usable, boolean ready, boolean eligible, String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", ready);
        result.put("usable", usable);
        result.put("productionEligible", eligible);
        result.put("reason", safeValue(reason, ""));
        return Map.copyOf(result);
    }

    private static Map<String, Object> componentStatus(
            boolean usable, boolean ready, boolean durable, boolean eligible,
            boolean productionLike, String name) {
        String reason = usable ? "" : !ready ? name + " is not ready"
                : productionLike && !durable ? name + " is not durable"
                : productionLike && !eligible ? name + " is not production eligible" : name + " is unusable";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", ready);
        result.put("usable", usable);
        result.put("durable", durable);
        result.put("productionEligible", eligible);
        result.put("reason", reason);
        return Map.copyOf(result);
    }

    private static void addStoreReason(
            List<String> reasons, boolean usable, boolean ready, boolean durable, boolean eligible,
            boolean productionLike, String name) {
        if (usable) return;
        if (!ready) reasons.add(name + " is not ready");
        else if (productionLike && !durable) reasons.add(name + " is not durable");
        else if (productionLike && !eligible) reasons.add(name + " is not production eligible");
        else reasons.add(name + " is unusable");
    }

    private static String providerReason(
            boolean usable, boolean ready, boolean noCapabilities, boolean noBoundary,
            boolean eligible, boolean productionLike, String name) {
        if (usable) return "";
        if (!ready) return name + " is not ready";
        if (noCapabilities) return name + " declares no capabilities";
        if (noBoundary) return name + " has no processing boundary";
        if (productionLike && !eligible) return name + " is not production eligible";
        return name + " is unusable";
    }

    private static Map<String, Object> providerStatus(
            String id, boolean ready, boolean usable, boolean productionEligible,
            Set<?> capabilities, ProcessingBoundary boundary, String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("providerId", id);
        result.put("ready", ready);
        result.put("usable", usable);
        result.put("productionEligible", productionEligible);
        result.put("boundary", boundary == null ? "unknown" : boundary.name());
        result.put("capabilities", capabilities.stream().map(String::valueOf).sorted().toList());
        result.put("reason", safeValue(reason, ""));
        return Map.copyOf(result);
    }

    private static boolean usableProcessingProvider(
            MediaProcessingProvider provider, boolean productionLike) {
        try {
            if (!(provider.ready() && provider.capabilities() != null
                    && !provider.capabilities().isEmpty()
                    && provider.processingBoundary() != null
                    && (!productionLike || provider.productionEligible()))) {
                return false;
            }
            // Keep availability probes and job selection aligned with the full
            // provider identity/profile validation used by runtime readiness.
            provider.verifyReady();
            return true;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static boolean usableStreamingProvider(
            MediaStreamingProvider provider, boolean productionLike) {
        try {
            return provider.ready() && provider.capabilities() != null
                    && !provider.capabilities().isEmpty()
                    && provider.processingBoundary() != null
                    && (!productionLike || provider.productionEligible());
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static boolean safeReady(java.util.function.BooleanSupplier probe) {
        try { return probe.getAsBoolean(); }
        catch (RuntimeException failure) { return false; }
    }

    private static boolean safeBoolean(java.util.function.BooleanSupplier probe) {
        return safeReady(probe);
    }

    private static ProcessingBoundary safeBoundary(
            java.util.function.Supplier<ProcessingBoundary> probe) {
        try { return probe.get(); }
        catch (RuntimeException failure) { return null; }
    }

    private static Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType> safeCapabilities(
            java.util.function.Supplier<Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType>> probe) {
        try {
            Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType> values = probe.get();
            return values == null ? Set.of() : Set.copyOf(values);
        } catch (RuntimeException failure) { return Set.of(); }
    }

    private static Set<com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind> safeStreamCapabilities(
            java.util.function.Supplier<Set<com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind>> probe) {
        try {
            Set<com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind> values = probe.get();
            return values == null ? Set.of() : Set.copyOf(values);
        } catch (RuntimeException failure) { return Set.of(); }
    }

    private static String safeText(java.util.function.Supplier<String> probe, String fallback) {
        try { return safeValue(probe.get(), fallback); }
        catch (RuntimeException failure) { return fallback; }
    }

    private static String safeValue(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private record Readiness(
            boolean ready,
            boolean coreExecutionReady,
            boolean fullProductReady,
            Map<String, Object> components,
            List<String> reasons) {
        private Readiness {
            components = Map.copyOf(components);
            reasons = List.copyOf(reasons);
        }

        private Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ready", ready);
            result.put("coreExecutionReady", coreExecutionReady);
            result.put("fullProductReady", fullProductReady);
            result.put("components", components);
            result.put("reasons", reasons);
            return Map.copyOf(result);
        }
    }

    @Override
    public synchronized void close() {
        Integer copyDepth = artifactCopyDepth.get();
        if (copyDepth != null && copyDepth > 0) {
            throw new IllegalStateException("Cannot close MediaRuntime from an active artifact copy");
        }
        boolean interrupted = false;
        RuntimeException failure = null;
        if (closeCompleted) return;
        synchronized (artifactReadLifecycle) {
            closed.set(true);
            while (activeArtifactCopies != 0) {
                try {
                    artifactReadLifecycle.wait();
                } catch (InterruptedException interruption) {
                    interrupted = true;
                }
            }
        }
        activeJobs.values().forEach(control -> {
            control.cancellation().cancel();
            control.future().cancel(true);
        });
        if (!transcodeActivationScheduler.shutdownAndAwait(Duration.ofSeconds(60))) {
            if (interrupted) Thread.currentThread().interrupt();
            throw new IllegalStateException("Transcode activation workers did not stop; durable stores remain open");
        }
        if (nativeLifecycleSubscriberWorker != null) {
            failure = close(nativeLifecycleSubscriberWorker, failure);
        }
        if (grpcCapture != null) failure = close(grpcCapture, failure);
        recoveryScheduler.shutdownNow();
        if (lifecycleBridgeScheduler != null) lifecycleBridgeScheduler.shutdownNow();
        recorderRenderExecutor.shutdownNow();
        shutdownSourceRightsExecutor();
        activeJobs.clear();
        activeStreams.values().forEach(control -> control.cancellation().cancel());
        activeStreamFrames.values().forEach(future -> future.cancel(true));
        activeStreams.clear();
        activeStreamFrames.clear();
        streamOperationLocks.clear();
        closingStreams.clear();
        for (int index = lifecycleOutboxSources.size() - 1; index >= 0; index--) {
            failure = close(lifecycleOutboxSources.get(index), failure);
        }
        failure = close(lifecyclePublisher, failure);
        failure = close(nativeLifecycleFeed, failure);
        failure = close(semanticRedaction, failure);
        for (int index = streamingProviders.size() - 1; index >= 0; index--) {
            failure = close(streamingProviders.get(index), failure);
        }
        for (int index = processingProviders.size() - 1; index >= 0; index--) {
            failure = close(processingProviders.get(index), failure);
        }
        if (consentAuthority != null) failure = close(consentAuthority, failure);
        if (sourceAuthorizationAuthority != null) failure = close(sourceAuthorizationAuthority, failure);
        if (transcodeProfileAuthority != null) failure = close(transcodeProfileAuthority, failure);
        // The two adapters stop before their one shared engine, executor, and audit sink are closed.
        if (sharedPolicyRuntime != null) failure = close(sharedPolicyRuntime, failure);
        if (transcriptStore != null) failure = close(transcriptStore, failure);
        failure = close(streamStore, failure);
        failure = close(jobStore, failure);
        failure = close(artifactStore, failure);
        failure = close(connectionPoolMeters, failure);
        failure = close(sourceAuthorizationMeters, failure);
        metricsRegistry.close();
        closeCompleted = true;
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) throw failure;
    }

    private void recordUnclaimedJobFailure(ProcessingJob accepted, RuntimeException failure) {
        if (!jobStore.durable()) return;
        try {
            jobStore.failUnclaimedJob(accepted, transition(accepted, JobStatus.FAILED,
                    Map.of("providerOutcome", "NO_EFFECT_PROVEN"), "ATTEMPT_NOT_ADMITTED"));
        } catch (RuntimeException reconciliationFailure) {
            failure.addSuppressed(reconciliationFailure);
        }
    }

    private record ActivatedTranscode(MediaRuntimeContracts.TranscodeActivation activation,
                                      MediaTranscodeSubmissionSnapshot.DispatchAuthority authority) { }

    private CompletableFuture<?> activateScheduledTranscode(
            ProcessingJob accepted, ProcessingJobRequest request, List<MediaProcessingProvider> providers,
            Cancellation cancellation, MediaSourceAuthorizationContracts.Evidence evidence,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution execution, MediaArtifact source) {
        if (closed.get() || cancellation.cancelled() || execution.deadline().expired()) {
            if (!closed.get() && cancellation.cancelled()) {
                finalizeScheduledTranscodeCancellation(accepted);
            }
            return CompletableFuture.failedFuture(new CancellationException("transcode activation stopped before dispatch"));
        }
        try {
            // Admission already verified the delegation. Activation only revalidates source/profile
            // authority and commits the fenced reservation. startJob checks current workload
            // delegation again before the provider effect marker, after this durable work.
            return startJob(accepted, request, providers, cancellation, evidence, authenticated, execution, source);
        } catch (RuntimeException failure) {
            if (!closed.get()) finalizeScheduledTranscodeCancellation(accepted);
            throw failure;
        }
    }

    private void finalizeScheduledTranscodeCancellation(ProcessingJob accepted) {
        // The store locks the exact reservation and verifies the unmarked attempt before committing.
        ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
        Map<String, Object> requested = canonicalCancellationRequest(latest.result());
        if (latest.status() == JobStatus.ACCEPTED && requested != null
                && "NO_DISPATCH".equals(requested.get("providerOutcome"))) {
            try {
                ProcessingJob cancelled = confirmedCancellation(latest, "NO_DISPATCH_PROVEN");
                jobStore.reconcileExpired(latest, cancelled, lifecycleEvent(latest, cancelled, "INTERNAL"));
            } catch (com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException raced) {
                // A concurrent transition owns the row. Never overwrite it.
            }
        }
    }

    private ActivatedTranscode activateCanonicalTranscode(
            ProcessingJob accepted, ProcessingJobRequest request, MediaArtifact source,
            MediaProcessingProvider provider, AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution execution, Instant leaseExpiry) {
        if (execution == null || transcodeProfileAuthority == null || sourceAuthorizationAuthority == null) {
            throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "TRANSCODE", "typed transcode authority is unavailable");
        }
        execution.snapshot().requireJobBinding(accepted);
        Instant checkedAt = clock.instant();
        var profile = transcodeProfileAuthority.revalidate(execution.profileDecision(),
                execution.snapshot().inputs(), authenticated);
        if (!sameProfileApproval(profile, execution.profileDecision(), execution.snapshot().inputs(), checkedAt)
                || !(provider instanceof MediaDevFfmpegTranscodeProvider local)
                || !local.matchesDeployment(profile.configurationDigest(), profile.targetSchemaDigest())
                || !currentTranscodeProfileMatches(
                        profile, execution.snapshot(), execution.reservation())) {
            throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "TRANSCODE_PROFILE", "current profile and destination approval changed or expired");
        }
        // This also reloads the exact source and checks consent. Revalidate once
        // per boundary against the original evidence, including its revocation epoch.
        Evidence freshRights = Objects.requireNonNull(requireCurrentSourceAuthorization(
                request, source, provider, execution.sourceRights(), authenticated));
        if (accepted.status() != JobStatus.ACCEPTED) {
            throw new IllegalStateException("canonical transcode activation requires an accepted reservation");
        }
        // The store checks the actual job and attempt fence under lock during activation.
        // The initial fence is fixed by the atomic reservation contract.
        String attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                accepted.tenantId(), accepted.jobId(), MediaTranscodeSubmissionSnapshot.FIRST_ATTEMPT);
        String dispatchIntentId = "media-dispatch-intent-v1:" + attemptId.substring("media-attempt-v1:".length());
        Instant validUntil = min(profile.validUntil(), freshRights.expiresAt(), source.expiresAt());
        if (!validUntil.isAfter(checkedAt)) {
            throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "TRANSCODE_AUTHORITY", "current transcode authority has expired");
        }
        List<String> decisionRefs = List.of(profile.decisionRef(), freshRights.rightsDecisionId(),
                freshRights.policyDecisionId());
        var activationAuthority = new MediaTranscodeSubmissionSnapshot.DispatchAuthority(
                accepted.tenantId(), accepted.principalId(), accepted.jobId(), accepted.requestFingerprint(),
                dispatchIntentId, accepted.version(), MediaTranscodeSubmissionSnapshot.INITIAL_RESERVATION_FENCE,
                checkedAt, validUntil, decisionRefs);
        var activation = jobStore.activateTranscodeReservationWithReadback(accepted, execution.snapshot(),
                execution.reservation(), activationAuthority, workerId, leaseExpiry);
        JobLease lease = activation.lease();
        ProcessingJob running = activation.running();
        var markerAuthority = new MediaTranscodeSubmissionSnapshot.DispatchAuthority(
                running.tenantId(), running.principalId(), running.jobId(), running.requestFingerprint(),
                dispatchIntentId, running.version(), lease.fencingToken(), checkedAt, validUntil, decisionRefs);
        return new ActivatedTranscode(activation, markerAuthority);
    }

    private MediaTranscodeSubmissionSnapshot.DispatchAuthority revalidateTranscodeAtEffectBoundary(
            ProcessingJob running, ProcessingJobRequest request, MediaArtifact source,
            MediaProcessingProvider provider, MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution execution, ActivatedTranscode activated,
            ProcessingContext.MonotonicDeadline jobBudget, Cancellation cancellation) {
        Instant checkedAt = clock.instant();
        WorkloadDelegationGateway.Outcome delegation = workloadDelegation == null ? null
                : requireCurrentWorkloadDelegation(running, activated.activation().attempt().attemptNumber());
        if (cancellation.cancelled() || jobBudget.expired() || closed.get()) {
            throw new CancellationException("transcode stopped before effect authorization");
        }
        Future<SourceAuthorizationReadback> sourceCheck;
        long deadline = System.nanoTime() + Math.min(SOURCE_RIGHTS_CHECK_BUDGET.toNanos(),
                Math.max(0, jobBudget.remainingNanos()));
        try {
            sourceCheck = sourceRightsExecutor().submit(() -> {
                // Authorization already reads and checks the exact opaque source version.
                // Reuse that same readback for expiry and rights instead of querying it twice.
                SourceAuthorizationReadback readback = currentSourceAuthorization(
                        request, source, provider, execution.sourceRights(), authenticated);
                Objects.requireNonNull(readback.evidence());
                return readback;
            });
        } catch (RejectedExecutionException saturated) {
            throw new SourceRightsCheckUnavailableException("source-rights check executor is unavailable", saturated);
        }
        try {
            var currentProfile = transcodeProfileAuthority.revalidate(execution.profileDecision(),
                    execution.snapshot().inputs(), authenticated);
            if (!sameProfileApproval(currentProfile, execution.profileDecision(), execution.snapshot().inputs(), checkedAt)
                    || !(provider instanceof MediaDevFfmpegTranscodeProvider local)
                    || !local.matchesDeployment(currentProfile.configurationDigest(), currentProfile.targetSchemaDigest())
                    || !currentTranscodeProfileMatches(
                            currentProfile, execution.snapshot(), execution.reservation())) {
                throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        "TRANSCODE_PROFILE", "current profile and destination approval changed or expired at effect boundary");
            }
            SourceAuthorizationReadback sourceAuthority;
            while (true) {
                if (cancellation.cancelled() || closed.get() || jobBudget.expired()) {
                    throw new CancellationException("transcode stopped during effect authorization");
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new TimeoutException("source-rights check budget expired");
                try {
                    sourceAuthority = sourceCheck.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)),
                            TimeUnit.NANOSECONDS);
                    break;
                } catch (TimeoutException polling) {
                    if (System.nanoTime() >= deadline) throw polling;
                }
            }
            Evidence rights = sourceAuthority.evidence();
            Instant validUntil = min(currentProfile.validUntil(), rights.expiresAt(), sourceAuthority.source().expiresAt());
            if (delegation != null) {
                Instant delegationFreshUntil = delegation.checkedAt().plus(MediaJobWorkloadDelegation.MAX_RECHECK_AGE)
                        .plus(MediaJobWorkloadDelegation.CLOCK_SKEW);
                validUntil = min(validUntil, delegation.expiresAt(), delegationFreshUntil);
            }
            if (!validUntil.isAfter(clock.instant())) {
                throw new MediaCapabilityNotAdmittedException(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                        "TRANSCODE_AUTHORITY", "profile, rights, or source expired before provider effect");
            }
            var prior = activated.authority();
            return new MediaTranscodeSubmissionSnapshot.DispatchAuthority(
                    running.tenantId(), running.principalId(), running.jobId(), running.requestFingerprint(),
                    prior.dispatchIntentId(), running.version(), activated.activation().lease().fencingToken(), checkedAt, validUntil,
                    List.of(currentProfile.decisionRef(), rights.rightsDecisionId(), rights.policyDecisionId()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SourceRightsCheckUnavailableException("source-rights check was interrupted", interrupted);
        } catch (TimeoutException timedOut) {
            throw new SourceRightsCheckUnavailableException("source-rights check exceeded its budget", timedOut);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new SourceRightsCheckUnavailableException("source-rights check failed", failed);
        } finally {
            if (!sourceCheck.isDone()) sourceCheck.cancel(true);
        }
    }


    private void finalizeUnmarkedTranscode(
            ActivatedTranscode activated, CanonicalTranscodeExecution execution, ProcessingJob latest) {
        ProcessingJob terminal = canonicalCancellationRequest(latest.result()) != null
                ? confirmedCancellation(latest, "NO_DISPATCH_PROVEN")
                : transition(latest, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                        "TRANSCODE_NOT_DISPATCHED");
        jobStore.finalizeUnmarkedTranscode(activated.activation(), execution.snapshot(), execution.reservation(),
                latest, terminal, lifecycleEvent(latest, terminal, "INTERNAL"));
    }

    private static Instant min(Instant first, Instant second, Instant third) {
        Instant result = first.isBefore(second) ? first : second;
        return result.isBefore(third) ? result : third;
    }

    private static boolean sameProfileApproval(
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority.Decision current,
            com.ghatana.media.runtime.MediaTranscodeProfileAuthority.Decision accepted,
            MediaTranscodeSubmissionSnapshot.Inputs inputs, Instant now) {
        return current != null && current.binds(inputs, now)
                && current.profileVersionRef().equals(accepted.profileVersionRef())
                && current.providerProfileRef().equals(accepted.providerProfileRef())
                && current.providerProfileVersion().equals(accepted.providerProfileVersion())
                && current.configurationDigest().equals(accepted.configurationDigest())
                && current.targetSchemaDigest().equals(accepted.targetSchemaDigest())
                && current.maximumInputBytes() == accepted.maximumInputBytes()
                && current.maximumOutputBytes() == accepted.maximumOutputBytes()
                && current.maximumAttempts() == accepted.maximumAttempts()
                && current.maximumCostUnits() == accepted.maximumCostUnits()
                && current.maximumDurationMs() == accepted.maximumDurationMs()
                && current.destinationClassification().equals(accepted.destinationClassification())
                && current.decisionRef().equals(accepted.decisionRef());
    }

    private CompletableFuture<ProcessingOutcome> startJob(
            ProcessingJob accepted,
            ProcessingJobRequest request,
            List<MediaProcessingProvider> providers,
            Cancellation cancellation,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return startJob(accepted, request, providers, cancellation, sourceAuthorization, authenticated, null);
    }

    private CompletableFuture<ProcessingOutcome> startJob(
            ProcessingJob accepted,
            ProcessingJobRequest request,
            List<MediaProcessingProvider> providers,
            Cancellation cancellation,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution transcodeExecution) {
        return startJob(accepted, request, providers, cancellation, sourceAuthorization, authenticated,
                transcodeExecution, null);
    }

    private CompletableFuture<ProcessingOutcome> startJob(
            ProcessingJob accepted,
            ProcessingJobRequest request,
            List<MediaProcessingProvider> providers,
            Cancellation cancellation,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution transcodeExecution,
            MediaArtifact admittedSource) {
        Duration maximumDuration = transcodeExecution == null
                || transcodeExecution.maximumDuration().compareTo(config.jobTimeout()) > 0
                ? config.jobTimeout() : transcodeExecution.maximumDuration();
        final ProcessingContext.MonotonicDeadline jobBudget = transcodeExecution == null
                ? ProcessingContext.MonotonicDeadline.after(maximumDuration)
                : transcodeExecution.deadline().boundedBy(config.jobTimeout());
        final Instant jobDeadline = Instant.now().plusNanos(Math.max(0, jobBudget.remainingNanos()));
        ArtifactVersion expectedVersion;
        try {
            expectedVersion = new ArtifactVersion(accepted.expectedArtifactVersion());
        } catch (RuntimeException missingVersion) {
            ProcessingJob failed = transition(
                    accepted, JobStatus.FAILED, Map.of(), "ARTIFACT_VERSION_REQUIRED");
            jobStore.update(accepted, failed);
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Media job is missing its pinned artifact version", missingVersion));
        }
        final MediaArtifact currentArtifact;
        try {
            // Activation re-reads the source and verifies its current owner, version, digest and expiry.
            // The admission read is sufficient until that boundary for this exact typed request.
            if (transcodeExecution != null && admittedSource != null) {
                transcodeExecution.snapshot().requireJobBinding(accepted);
                currentArtifact = sourceAuthorization != null
                        && admittedSource.tenantId().equals(accepted.tenantId())
                        && admittedSource.principalId().equals(accepted.principalId())
                        && admittedSource.artifactId().equals(accepted.artifactId())
                        && admittedSource.version().equals(expectedVersion)
                        && admittedSource.versionId().equals(sourceAuthorization.sourceVersionId())
                        && admittedSource.versionId().equals(transcodeExecution.snapshot().inputs().source().versionId())
                        && admittedSource.sha256().equals(sourceAuthorization.sourceSha256()) ? admittedSource : null;
            } else currentArtifact = sourceAuthorization != null && !sourceAuthorization.sourceVersionId().isBlank()
                    ? artifactStore.artifact(accepted.tenantId(), new MediaArtifactVersionReference(
                            accepted.artifactId(), sourceAuthorization.sourceVersionId()))
                            .filter(value -> value.principalId().equals(accepted.principalId()))
                            .filter(value -> value.version().equals(expectedVersion)).orElse(null)
                    : artifactStore.artifact(accepted.tenantId(), accepted.artifactId(), expectedVersion)
                    .filter(value -> value.principalId().equals(accepted.principalId()))
                    .orElse(null);
        } catch (RuntimeException failure) {
            if (transcodeExecution == null || !closed.get() && !cancellation.cancelled()) {
                recordUnclaimedJobFailure(accepted, failure);
            }
            throw failure;
        }
        if (currentArtifact == null) {
            ProcessingJob failed = transition(
                    accepted, JobStatus.FAILED, Map.of(), "ARTIFACT_VERSION_STALE");
            jobStore.update(accepted, failed);
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Media artifact version is stale or no longer owned by the job principal"));
        }
        final MediaArtifact dispatchArtifact = currentArtifact;
        final ActivatedTranscode activatedTranscode;
        final JobLease lease;
        if (transcodeExecution != null && (cancellation.cancelled() || jobBudget.expired() || closed.get())) {
            if (!closed.get() && cancellation.cancelled()) finalizeScheduledTranscodeCancellation(accepted);
            return CompletableFuture.failedFuture(new CancellationException("transcode activation stopped before dispatch"));
        }
        try {
            if (transcodeExecution != null) {
                activatedTranscode = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.ACTIVATION,
                        () -> activateCanonicalTranscode(accepted, request, dispatchArtifact,
                                providers.getFirst(), authenticated, transcodeExecution, jobDeadline.plusSeconds(30)));
                lease = activatedTranscode.activation().lease();
            } else {
                activatedTranscode = null;
                lease = jobStore.claim(accepted, workerId, jobDeadline.plusSeconds(30));
            }
        } catch (RuntimeException failure) {
            recordUnclaimedJobFailure(accepted, failure);
            throw failure;
        }
        final ProcessingJob runningCandidate = new ProcessingJob(
                    accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(), accepted.artifactId(),
                    accepted.jobType(), accepted.providerId(), JobStatus.RUNNING, accepted.createdAt(),
                    Instant.now(), null, Map.of(), "", accepted.version() + 1,
                    accepted.expectedArtifactVersion(), accepted.requestFingerprint(),
                    accepted.canonicalTargetOperationRef(), accepted.canonicalTargetOperationVersion());
        final Semaphore tenantPermits = config.maximumConcurrentJobsPerTenant() > 0
                ? tenantConcurrency.computeIfAbsent(accepted.tenantId(),
                        tenant -> new Semaphore(config.maximumConcurrentJobsPerTenant(), true))
                : null;
        if (tenantPermits != null && !tenantPermits.tryAcquire()) {
            ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            try {
                if (activatedTranscode == null) {
                    jobStore.update(latest, transition(latest, JobStatus.FAILED, Map.of(), "TENANT_CONCURRENCY_LIMIT"));
                } else finalizeUnmarkedTranscode(activatedTranscode, transcodeExecution, latest);
            } finally {
                jobStore.release(lease);
            }
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Media per-tenant job concurrency limit reached"));
        }
        if (!concurrency.tryAcquire()) {
            releaseTenantPermit(accepted.tenantId(), tenantPermits);
            ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
            try {
                if (activatedTranscode == null) {
                    jobStore.update(latest, transition(latest, JobStatus.FAILED, Map.of(), "CONCURRENCY_LIMIT"));
                } else finalizeUnmarkedTranscode(activatedTranscode, transcodeExecution, latest);
            } finally {
                jobStore.release(lease);
            }
            return CompletableFuture.failedFuture(new IllegalStateException("Media job concurrency limit reached"));
        }
        final ProcessingJob running;
        ProcessingAttempt attempt;
        boolean transcodeMarkerAttempted = false;
        io.micrometer.core.instrument.Timer.Sample attemptSample = workflowMetrics.startTimer();
        try {
            if (activatedTranscode != null) {
                running = activatedTranscode.activation().running();
                attempt = activatedTranscode.activation().attempt();
                if (cancellation.cancelled() || jobBudget.expired() || closed.get()) {
                    throw new CancellationException("transcode activation stopped before effect");
                }
                Optional<com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity> identity =
                        providers.getFirst().prepareAttemptIdentity(
                                request, dispatchArtifact, ProviderAttemptContext.from(attempt));
                if (identity.isEmpty()) {
                    throw new IllegalStateException("typed transcode provider did not prepare its stable attempt identity");
                }
                var prepared = identity.orElseThrow();
                var effectAuthority = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.EFFECT_AUTHORITY,
                        () -> revalidateTranscodeAtEffectBoundary(running, request, dispatchArtifact,
                                providers.getFirst(), authenticated, transcodeExecution, activatedTranscode, jobBudget,
                                cancellation));
                if (cancellation.cancelled() || jobBudget.expired() || closed.get()) {
                    throw new CancellationException("transcode stopped before effect marker");
                }
                transcodeMarkerAttempted = true;
                attempt = transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.EFFECT_PERSIST,
                        () -> jobStore.markTranscodeEffectStartedWithReceipt(activatedTranscode.activation(),
                                transcodeExecution.snapshot(), transcodeExecution.reservation(), effectAuthority, prepared));
            } else if (jobStore.durable()) {
                AttemptStart started = jobStore.startAttempt(accepted, runningCandidate, lease, 1,
                        attemptFingerprint(request, dispatchArtifact, providers.getFirst()));
                running = started.running();
                attempt = started.attempt();
                Optional<com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity> identity =
                        providers.getFirst().prepareAttemptIdentity(
                                request, dispatchArtifact, ProviderAttemptContext.from(attempt));
                if (identity.isPresent()) {
                    var prepared = identity.orElseThrow();
                    attempt = jobStore.recordProviderReceipt(attempt, lease,
                            prepared.providerOperationId(), prepared.providerReceiptId());
                }
            } else {
                running = jobStore.update(accepted, runningCandidate);
                attempt = null;
            }
        } catch (RuntimeException failure) {
            concurrency.release();
            releaseTenantPermit(accepted.tenantId(), tenantPermits);
            try {
                ProcessingJob latest = jobStore.find(accepted.tenantId(), accepted.jobId()).orElse(accepted);
                if (transcodeExecution != null && latest.status() == JobStatus.RUNNING) {
                    try {
                        finalizeUnmarkedTranscode(activatedTranscode, transcodeExecution, latest);
                    } catch (RuntimeException unproven) {
                        if (!transcodeMarkerAttempted) throw unproven;
                        // A marker commit may have succeeded despite a failed response. Only a
                        // fresh fenced read may transition the still-running job to unknown.
                        ProcessingJob current = jobStore.find(accepted.tenantId(), accepted.jobId()).orElseThrow();
                        if (current.status() == JobStatus.RUNNING) {
                            ProcessingJob unknown = transition(current, JobStatus.OUTCOME_UNKNOWN,
                                    Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN");
                            jobStore.update(lease, current, unknown);
                        }
                    }
                } else if (latest.status() == JobStatus.ACCEPTED) {
                    jobStore.update(latest, transition(latest, JobStatus.FAILED,
                            Map.of("providerOutcome", "NO_EFFECT_PROVEN"), "ATTEMPT_NOT_ADMITTED"));
                }
            } catch (RuntimeException recoveryFailure) {
                audit.error("MEDIA_TRANSCODE_RECOVERY_FAILED tenantId={} jobId={} failureType={}",
                        accepted.tenantId(), accepted.jobId(), recoveryFailure.getClass().getSimpleName());
            } finally {
                jobStore.release(lease);
            }
            return CompletableFuture.failedFuture(failure);
        } finally {
            workflowMetrics.stopTimer(attemptSample, MediaWorkflowMetrics.Stage.ATTEMPT);
        }
        final ProcessingAttempt dispatchAttempt = attempt;
        final java.util.concurrent.atomic.AtomicReference<CompletableFuture<Map<String, Object>>> activeProvider =
                new java.util.concurrent.atomic.AtomicReference<>();
        CompletableFuture<ProcessingOutcome> providerFuture = dispatchProcessing(
                request, dispatchArtifact, providers, 0, dispatchAttempt, cancellation, activeProvider,
                jobDeadline, jobBudget, sourceAuthorization, authenticated);
        CompletableFuture<ProcessingOutcome> terminalFuture = providerFuture.whenComplete((outcome, failure) -> {
            concurrency.release();
            releaseTenantPermit(accepted.tenantId(), tenantPermits);
            Throwable cause = failure == null ? null : unwrap(failure);
            boolean preDispatchNoEffect = cause instanceof PreDispatchNoEffectException;
            boolean timedOut = isProviderTimeout(cause);
            if (timedOut) {
                cancellation.cancel();
                CompletableFuture<Map<String, Object>> active = activeProvider.get();
                if (active != null) active.cancel(true);
            }

            // Provider result with any inline synthesized audio replaced by its canonical artifact reference.
            final java.util.concurrent.atomic.AtomicReference<Map<String, Object>> registeredResult =
                    new java.util.concurrent.atomic.AtomicReference<>();
            if (!lease.tenantId().equals(running.tenantId()) || !lease.jobId().equals(running.jobId())) {
                throw new IllegalStateException("Provider completion has a mismatched job lease");
            }
            var finalization = jobStore.readForFinalization(lease);
            Optional<ProcessingJob> current = finalization.job();
            if (current.isEmpty() || terminal(current.get().status())) {
                jobStore.release(lease);
                return;
            }
            if (!finalization.leaseValid()) {
                audit.warn("MEDIA_JOB_STALE_WORKER_REJECTED tenantId={} jobId={} fencingToken={}",
                        running.tenantId(), running.jobId(), lease.fencingToken());
                return;
            }
            ProcessingJob value = current.get();
            ProcessingJob terminal;
            if (timedOut) {
                terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                        Map.of(
                                "failureType", TimeoutException.class.getSimpleName(),
                                "providerOutcome", "UNKNOWN"),
                        "PROCESSING_OUTCOME_UNKNOWN");
            } else if ((cancellation.cancelled()
                    || cause instanceof java.util.concurrent.CancellationException)
                    && !hasDefinitiveProviderOutcome(outcome) && !preDispatchNoEffect) {
                if (closed.get()) {
                    audit.warn("MEDIA_JOB_LOCAL_CANCELLATION_UNCONFIRMED tenantId={} jobId={} status={}",
                            value.tenantId(), value.jobId(), value.status());
                    jobStore.release(lease);
                    return;
                }
                ProcessingJob cancellationBase = cancellation.cancelled()
                        ? jobStore.find(value.tenantId(), value.jobId()).orElse(value)
                        : value;
                Map<String, Object> cancellationResult = new LinkedHashMap<>(cancellationBase.result());
                cancellationResult.put("failureType", cause == null
                        ? "Cancellation"
                        : cause.getClass().getSimpleName());
                if (cancellation.cancelled()) {
                    cancellationResult.putIfAbsent("cancellationOutcome", "UNCONFIRMED");
                }
                cancellationResult.put("providerOutcome", "UNKNOWN");
                terminal = transition(cancellationBase, JobStatus.OUTCOME_UNKNOWN,
                        cancellationResult,
                        cancellation.cancelled()
                                ? "PROCESSING_CANCELLED_UNCONFIRMED"
                                : "PROCESSING_OUTCOME_UNKNOWN");
            } else if (preDispatchNoEffect) {
                Map<String, Object> denial = new LinkedHashMap<>();
                denial.put("providerOutcome", "NO_EFFECT_PROVEN");
                Throwable denialCause = cause.getCause();
                boolean policyDenied = false;
                boolean deadlineExpiredBeforeProvider = denialCause instanceof PreDispatchDeadlineExceededException;
                boolean workloadDenied = denialCause instanceof WorkloadDelegationDeniedException;
                boolean workloadConflict = denialCause instanceof WorkloadDelegationConflictException;
                if (workloadDenied || workloadConflict) {
                    denial.put("workloadDecision", workloadDenied ? "DENIED"
                            : "CONFLICT_OR_EXPIRED");
                }
                if (deadlineExpiredBeforeProvider) {
                    denial.put("deadlineOutcome", "EXPIRED_BEFORE_PROVIDER_HANDOFF");
                } else if (denialCause instanceof MediaAuthorizationDeniedException denied) {
                    denial.put("authorizationOutcome", "DENIED");
                    denial.put("authorizationDenialReason", denied.reasonCode());
                } else if (denialCause instanceof MediaCapabilityNotAdmittedException denied) {
                    if (denied.reason() == MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED) {
                        denial.put("policyOutcome", "DENIED");
                        policyDenied = true;
                    } else {
                        denial.put("capabilityOutcome", "NOT_ADMITTED");
                    }
                    denial.put("capabilityReason", denied.reason().name());
                }
                if (cancellation.cancelled() && hasCanonicalCancellation(value)) {
                    terminal = confirmedCancellation(value, "NO_EFFECT_PROVEN");
                } else {
                    workflowMetrics.record(MediaWorkflowMetrics.Event.DENIED);
                    terminal = transition(value, JobStatus.FAILED,
                            denial,
                            workloadDenied ? "WORKLOAD_DELEGATION_DENIED"
                                    : workloadConflict ? "WORKLOAD_DELEGATION_CONFLICT_OR_EXPIRED"
                                    : deadlineExpiredBeforeProvider ? "PROCESSING_DEADLINE_EXCEEDED_BEFORE_PROVIDER"
                                    : policyDenied ? "MEDIA_POLICY_DENIED"
                                    : denialCause instanceof MediaCapabilityNotAdmittedException
                                            ? "MEDIA_CAPABILITY_NOT_ADMITTED"
                                            : "PROCESSING_BLOCKED_BEFORE_PROVIDER");
                }
            } else if (!provenTranscodeCancellation(value, dispatchAttempt,
                    outcome == null ? null : outcome.submission(),
                    outcome != null && outcome.provider() == providers.getFirst(), cancellation.cancelled())
                    && !workloadDelegationCurrent(value, dispatchAttempt)) {
                terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                        Map.of("providerOutcome", "UNKNOWN", "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                        "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
            } else if (cause != null) {
                // The provider call was dispatched. Network errors, malformed replies and local
                // cancellation cannot establish that the remote side had no effect.
                terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                        Map.of("failureType", cause.getClass().getSimpleName(),
                                "providerOutcome", "UNKNOWN"),
                        "PROCESSING_OUTCOME_UNKNOWN");
            } else {
                try {
                    if (dispatchAttempt != null && (outcome.provider() != providers.getFirst()
                            || outcome.submission() == null
                            || (outcome.submission().finality() != AttemptFinality.SUCCEEDED
                            && outcome.submission().finality() != AttemptFinality.FAILED
                            && outcome.submission().finality() != AttemptFinality.NO_EFFECT_PROVEN))) {
                        terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                                Map.of("providerOutcome", "UNKNOWN",
                                        "reconciliation", "exact provider receipt unavailable"),
                                "PROCESSING_OUTCOME_UNKNOWN");
                    } else if (dispatchAttempt != null && outcome.submission().finality() != AttemptFinality.SUCCEEDED) {
                        terminal = outcome.submission().finality() == AttemptFinality.NO_EFFECT_PROVEN
                                && hasCanonicalCancellation(value)
                                ? confirmedCancellation(value, "NO_EFFECT_PROVEN")
                                : transition(value, JobStatus.FAILED,
                                        Map.of("providerFinality", outcome.submission().finality().name()),
                                        outcome.submission().finality() == AttemptFinality.NO_EFFECT_PROVEN
                                                ? "PROVIDER_NO_EFFECT_PROVEN" : "PROVIDER_FINAL_FAILURE");
                    } else if (!workloadDelegationCurrent(value, dispatchAttempt)) {
                        terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                                Map.of("providerOutcome", "SUCCEEDED",
                                        "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                                "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
                    } else {
                    Map<String, Object> providerResult = dispatchAttempt == null ? outcome.result() : outcome.submission().result();
                    if (!isTypedCrossModal(value)) {
                        providerResult = withoutOutputVersionRefs(providerResult);
                    }
                    SynthesizedAudioRegistration audioRegistration = registerSynthesizedAudio(
                            request, dispatchArtifact, value, dispatchAttempt, outcome.provider(), providerResult);
                    DeliveryPackageRegistration deliveryRegistration = registerDeliveryPackage(
                            request, dispatchArtifact, value, dispatchAttempt, outcome.provider(), providerResult,
                            sourceAuthorization, authenticated, transcodeExecution);
                    providerResult = deliveryRegistration.providerResult();
                    if (audioRegistration.registeredArtifact() != null) {
                        providerResult = audioRegistration.providerResult();
                    }
                    registeredResult.set(providerResultForAttemptPersistence(value, providerResult));
                    Map<String, Object> modalityResult = MediaModalityContracts.governedResult(
                            request, dispatchArtifact, outcome.provider().providerId(),
                            outcome.provider().providerVersion(),
                            outcome.provider().modelVersion(request.jobType()),
                            providerResult, outcome.consent(),
                            outcome.provider().processingBoundary(),
                            outcome.provider().providerDataRetention());
                    Map<String, Object> governedResult = semanticRedaction.promoteIfRequested(
                            request, modalityResult, outcome.consent());
                    governedResult = completedResultWithOutputManifest(
                            value, governedResult,
                            audioRegistration.registeredArtifact() != null
                                    ? audioRegistration.registeredArtifact()
                                    : deliveryRegistration.registeredArtifact(),
                            false, deliveryRegistration.descriptor());
                    terminal = transition(value, outcome.provider().providerId(),
                            JobStatus.COMPLETED, governedResult, "");
                    }
                } catch (WorkloadDelegationLostBeforeArtifactEffectException authorityLost) {
                    terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                            Map.of("providerOutcome", "SUCCEEDED",
                                    "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                            "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
                } catch (RuntimeException redactionFailure) {
                    boolean providerSucceeded = dispatchAttempt != null && outcome != null
                            && outcome.submission() != null
                            && outcome.submission().finality() == AttemptFinality.SUCCEEDED;
                    terminal = transition(value, JobStatus.FAILED,
                            Map.of("failureType", redactionFailure.getClass().getSimpleName(),
                                    "providerOutcome", providerSucceeded ? "SUCCEEDED" : dispatchAttempt == null ? "LOCAL" : "UNKNOWN"),
                            redactionFailure instanceof SynthesizedAudioRegistrationException ? TTS_OUTPUT_REGISTRATION_FAILED
                                    : redactionFailure instanceof DeliveryPackageRegistrationException
                                            ? DELIVERY_PACKAGE_REGISTRATION_FAILED
                                    : providerSucceeded ? "RESULT_GOVERNANCE_FAILED"
                                    : dispatchAttempt == null ? "SEMANTIC_REDACTION_FAILED" : "PROCESSING_OUTCOME_UNKNOWN");
                    audit.warn(
                            "MEDIA_SEMANTIC_REDACTION_FAILED tenantId={} requestId={} jobId={} provider={} redactionProvider={} failureType={}",
                            request.tenantId(), request.requestId(), value.jobId(), value.providerId(),
                            semanticRedaction.providerId(), redactionFailure.getClass().getSimpleName());
                }
            }
            if (terminal.status() == JobStatus.COMPLETED
                    && !workloadDelegationCurrent(value, dispatchAttempt)) {
                // The provider completed, but a fresh Shared decision is required before the
                // durable Media job can expose or commit that result.
                terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                        Map.of("providerOutcome", "SUCCEEDED",
                                "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                        "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
            }
            ProviderSubmission submission = outcome == null ? null : outcome.submission();
            try {
                if (dispatchAttempt != null && preDispatchNoEffect) {
                    terminal = jobStore.markPreDispatchNoEffect(value, dispatchAttempt, terminal,
                            lifecycleEvent(value, terminal, request, dispatchArtifact));
                } else if (dispatchAttempt != null && submission != null
                        && submission.finality() != AttemptFinality.UNKNOWN) {
                    String operationId = submission.providerOperationId();
                    String receiptId = submission.providerReceiptId();
                    ProcessingAttempt recorded = dispatchAttempt.providerOperationId().equals(operationId)
                            && dispatchAttempt.providerReceiptId().equals(receiptId)
                            ? dispatchAttempt
                            : jobStore.recordProviderReceipt(dispatchAttempt, lease, operationId, receiptId);
                    ProviderAttemptObservation observation = new ProviderAttemptObservation(
                            recorded.query(), submission.finality(), receiptId,
                            "RESULT_GOVERNANCE_FAILED".equals(terminal.failureCode())
                                    || TTS_OUTPUT_REGISTRATION_FAILED.equals(terminal.failureCode())
                                    || DELIVERY_PACKAGE_REGISTRATION_FAILED.equals(terminal.failureCode())
                                    || "WORKLOAD_DELEGATION_NO_LONGER_CURRENT".equals(terminal.failureCode())
                                    ? Map.of()
                                    : observationResult(submission.result(), registeredResult.get()),
                            submission.provenanceDigest(), submission.observedAt());
                    if (terminal.status() == JobStatus.COMPLETED
                            && successFinalizationFenceLost(cancellation, jobBudget, true)) {
                        terminal = unknownAfterSuccessfulFinalization(value, cancellation);
                    }
                    if (terminal.status() == JobStatus.OUTCOME_UNKNOWN
                            && submission.finality() == AttemptFinality.SUCCEEDED) {
                        terminal = transition(value, JobStatus.OUTCOME_UNKNOWN, Map.of(),
                                terminal.failureCode().isBlank() ? "PROCESSING_OUTCOME_UNKNOWN"
                                        : terminal.failureCode());
                        terminal = jobStore.recordProviderSuccessWithUnknownJob(value, recorded, terminal,
                                observation,
                                unknownOutcomeEvent(terminal, dispatchArtifact.classification(),
                                        request.correlationId()));
                    } else if (terminal.status() == JobStatus.COMPLETED
                            && submission.finality() == AttemptFinality.SUCCEEDED
                            && request.jobType()
                                    == com.ghatana.media.runtime.MediaRuntimeContracts.JobType
                                            .SPEECH_TO_TEXT) {
                        Map.Entry<com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft, String>
                                transcript = speechTranscriptFinalization(request, dispatchArtifact, value,
                                        submission, providers.getFirst(), sourceAuthorization, authenticated);
                        if (!workloadDelegationCurrent(value, dispatchAttempt)) {
                            terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                                    Map.of("providerOutcome", "SUCCEEDED",
                                            "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                                    "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
                            terminal = jobStore.recordProviderSuccessWithUnknownJob(value, recorded, terminal,
                                    new ProviderAttemptObservation(recorded.query(), submission.finality(), receiptId,
                                            Map.of(), submission.provenanceDigest(), submission.observedAt()),
                                    unknownOutcomeEvent(terminal, dispatchArtifact.classification(),
                                            request.correlationId()));
                        } else if (successFinalizationFenceLost(cancellation, jobBudget, true)) {
                            terminal = unknownAfterSuccessfulFinalization(value, cancellation);
                            terminal = jobStore.recordProviderSuccessWithUnknownJob(value, recorded, terminal,
                                    observation,
                                    unknownOutcomeEvent(terminal, dispatchArtifact.classification(),
                                            request.correlationId()));
                        } else {
                            terminal = withResultAtSameRevision(terminal,
                                    completedResultWithOutputManifest(
                                            request.jobType(), terminal.result(), null, true));
                            MediaLifecycleEvent completedEvent = lifecycleEvent(
                                    value, terminal, request, dispatchArtifact);
                            terminal = jobStore.commitFinalOutcomeWithTranscript(value, recorded, terminal,
                                    observation, completedEvent, transcriptStore, transcript.getKey(),
                                    transcript.getValue(), jobBudget);
                        }
                    } else {
                        MediaLifecycleEvent finalEvent = lifecycleEvent(value, terminal, request, dispatchArtifact);
                        if (terminal.status() == JobStatus.COMPLETED
                                && submission.finality() == AttemptFinality.SUCCEEDED
                                && successFinalizationFenceLost(cancellation, jobBudget, true)) {
                            terminal = unknownAfterSuccessfulFinalization(value, cancellation);
                            terminal = jobStore.recordProviderSuccessWithUnknownJob(value, recorded, terminal,
                                    observation,
                                    unknownOutcomeEvent(terminal, dispatchArtifact.classification(),
                                            request.correlationId()));
                        } else if (terminal.status() == JobStatus.COMPLETED) {
                            if (!workloadDelegationCurrent(value, dispatchAttempt)) {
                                terminal = transition(value, JobStatus.OUTCOME_UNKNOWN,
                                        Map.of("providerOutcome", "SUCCEEDED",
                                                "workloadDecision", "UNAVAILABLE_OR_REVOKED"),
                                        "WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
                                terminal = jobStore.recordProviderSuccessWithUnknownJob(value, recorded, terminal,
                                        new ProviderAttemptObservation(recorded.query(), submission.finality(), receiptId,
                                                Map.of(), submission.provenanceDigest(), submission.observedAt()),
                                        unknownOutcomeEvent(terminal, dispatchArtifact.classification(),
                                                request.correlationId()));
                            } else {
                                jobStore.commitFinalOutcome(value, recorded, terminal, observation, finalEvent,
                                        jobBudget);
                            }
                        } else {
                            // Known provider failures and governance refusals remain final when the
                            // processing budget elapsed; the deadline fences late success only.
                            jobStore.commitFinalOutcome(value, recorded, terminal, observation, finalEvent);
                        }
                    }
                } else if (dispatchAttempt != null) {
                    ProcessingJob latestJob = cancellation.cancelled()
                            ? jobStore.find(value.tenantId(), value.jobId()).orElse(value)
                            : value;
                    if (latestJob.status() == JobStatus.OUTCOME_UNKNOWN
                            || latestJob.status() == JobStatus.COMPLETED
                            || latestJob.status() == JobStatus.FAILED
                            || latestJob.status() == JobStatus.CANCELLED) {
                        // A concurrent cancellation or owner finality already advanced
                        // the job. Never rewrite that newer durable state from this
                        // provider callback.
                        terminal = latestJob;
                    } else {
                        Map<String, Object> unknownResult = new LinkedHashMap<>(latestJob.result());
                        unknownResult.put("providerOutcome", "UNKNOWN");
                        ProcessingJob unknown = terminal.status() == JobStatus.OUTCOME_UNKNOWN
                                && latestJob == value ? terminal
                                : transition(latestJob, JobStatus.OUTCOME_UNKNOWN, unknownResult,
                                        "PROCESSING_OUTCOME_UNKNOWN");
                        jobStore.markOutcomeUnknown(latestJob, dispatchAttempt, unknown,
                                Map.of("providerOutcome", "UNKNOWN",
                                        "attemptNumber", dispatchAttempt.attemptNumber()),
                                lifecycleEvent(latestJob, unknown, request, dispatchArtifact));
                        terminal = unknown;
                    }
                } else {
                    if (terminal.status() == JobStatus.COMPLETED
                            && successFinalizationFenceLost(cancellation, jobBudget, false)) {
                        terminal = unknownAfterSuccessfulFinalization(value, cancellation);
                    }
                    jobStore.update(value, terminal);
                }
                audit.info("MEDIA_JOB_TERMINAL tenantId={} jobId={} type={} provider={} status={} failureCode={}",
                        value.tenantId(), value.jobId(), value.jobType(), value.providerId(),
                        terminal.status(), terminal.failureCode());
            } catch (RuntimeException updateFailure) {
                if (updateFailure instanceof MediaJobFinalizationDeadlineExceededException) {
                    try {
                        ProcessingJob latestJob = jobStore.find(value.tenantId(), value.jobId()).orElse(value);
                        if (latestJob.status() == JobStatus.RUNNING
                                && dispatchAttempt != null && submission != null
                                && submission.finality() == AttemptFinality.SUCCEEDED) {
                            ProcessingAttempt currentAttempt = jobStore.findProcessingAttempt(
                                    value.tenantId(), value.jobId(), dispatchAttempt.attemptNumber())
                                    .orElse(dispatchAttempt);
                            ProcessingJob unknown = transition(latestJob, JobStatus.OUTCOME_UNKNOWN,
                                    Map.of(),
                                    "PROCESSING_OUTCOME_UNKNOWN");
                            ProviderAttemptObservation successfulObservation = new ProviderAttemptObservation(
                                    currentAttempt.query(), submission.finality(), submission.providerReceiptId(),
                                    withoutInlineAudio(submission.result()), submission.provenanceDigest(),
                                    submission.observedAt());
                            terminal = unknown;
                            jobStore.recordProviderSuccessWithUnknownJob(latestJob, currentAttempt, unknown,
                                    successfulObservation,
                                    unknownOutcomeEvent(unknown, dispatchArtifact.classification(),
                                            request.correlationId()));
                        } else if (latestJob.status() == JobStatus.RUNNING && dispatchAttempt == null) {
                            ProcessingJob unknown = transition(latestJob, JobStatus.OUTCOME_UNKNOWN,
                                    Map.of(),
                                    "PROCESSING_OUTCOME_UNKNOWN");
                            terminal = unknown;
                            terminal = jobStore.update(latestJob, unknown);
                        } else if (terminal(latestJob.status())) {
                            // A concurrent owner result is authoritative; never relabel it UNKNOWN.
                            terminal = latestJob;
                        }
                    } catch (RuntimeException unknownFailure) {
                        audit.error("MEDIA_JOB_FINALIZATION_DEADLINE_UNKNOWN tenantId={} jobId={} failureType={}",
                                value.tenantId(), value.jobId(), unknownFailure.getClass().getSimpleName());
                    }
                } else if (dispatchAttempt != null
                        && submission != null && submission.finality() == AttemptFinality.SUCCEEDED) {
                    try {
                        ProcessingJob latestJob = jobStore.find(value.tenantId(), value.jobId()).orElse(value);
                        if (latestJob.status() == JobStatus.RUNNING) {
                            ProcessingAttempt currentAttempt = jobStore.findProcessingAttempt(
                                    value.tenantId(), value.jobId(), dispatchAttempt.attemptNumber())
                                    .orElse(dispatchAttempt);
                            ProcessingJob unknown = transition(latestJob, JobStatus.OUTCOME_UNKNOWN,
                                    Map.of(),
                                    request.jobType()
                                                    == com.ghatana.media.runtime.MediaRuntimeContracts.JobType
                                                            .SPEECH_TO_TEXT
                                            ? "TRANSCRIPT_FINALIZATION_OUTCOME_UNKNOWN"
                                            : "PROCESSING_FINALIZATION_OUTCOME_UNKNOWN");
                            ProviderAttemptObservation successfulObservation = new ProviderAttemptObservation(
                                    currentAttempt.query(), submission.finality(), submission.providerReceiptId(),
                                    withoutInlineAudio(submission.result()), submission.provenanceDigest(),
                                    submission.observedAt());
                            terminal = unknown;
                            jobStore.recordProviderSuccessWithUnknownJob(latestJob, currentAttempt, unknown,
                                    successfulObservation,
                                    unknownOutcomeEvent(unknown, dispatchArtifact.classification(),
                                            request.correlationId()));
                        } else if (latestJob.status() == JobStatus.OUTCOME_UNKNOWN
                                || latestJob.status() == JobStatus.COMPLETED
                                || latestJob.status() == JobStatus.FAILED
                                || latestJob.status() == JobStatus.CANCELLED) {
                            terminal = latestJob;
                        }
                    } catch (RuntimeException unknownFailure) {
                        audit.error("MEDIA_PROVIDER_SUCCESS_FINALIZATION_UNKNOWN tenantId={} jobId={} failureType={}",
                                value.tenantId(), value.jobId(), unknownFailure.getClass().getSimpleName());
                    }
                }
                log.error("Unable to persist terminal Media job state jobId={}", value.jobId(), updateFailure);
            } finally {
                if (terminal.status() == JobStatus.OUTCOME_UNKNOWN) {
                    workflowMetrics.record(MediaWorkflowMetrics.Event.UNKNOWN);
                }
                jobStore.release(lease);
            }
        });
        terminalFuture.whenComplete((ignoredResult, ignoredFailure) -> {
            if (!terminalFuture.isCancelled()) return;
            cancellation.cancel();
            providerFuture.cancel(true);
            CompletableFuture<Map<String, Object>> active = activeProvider.get();
            if (active != null) active.cancel(true);
        });
        return terminalFuture;
    }

    static final String TTS_OUTPUT_REGISTRATION_FAILED = "TTS_OUTPUT_REGISTRATION_FAILED";
    static final String DELIVERY_PACKAGE_REGISTRATION_FAILED = "DELIVERY_PACKAGE_REGISTRATION_FAILED";
    private static final java.util.Set<String> SYNTHESIZED_AUDIO_TYPES =
            java.util.Set.of("audio/wav", "audio/mpeg", "audio/ogg");

    /** The audio of a synthesis could not be registered as a canonical artifact version. */
    static final class SynthesizedAudioRegistrationException extends RuntimeException {
        SynthesizedAudioRegistrationException(String message, Throwable cause) { super(message, cause); }
    }

    private record SynthesizedAudioRegistration(Map<String, Object> providerResult, MediaArtifact registeredArtifact) { }

    static final class DeliveryPackageRegistrationException extends RuntimeException {
        DeliveryPackageRegistrationException(String message, Throwable cause) { super(message, cause); }
    }

    record DeliveryPackageRegistration(
            Map<String, Object> providerResult, MediaArtifact registeredArtifact,
            ProviderOutputDescriptor descriptor) { }

    /**
     * Remove any provider-authored manifest. Only the runtime's typed finalization paths can
     * declare a complete artifact output set.
     */
    static Map<String, Object> withoutOutputVersionRefs(Map<String, Object> result) {
        if (result == null || !result.containsKey("outputVersionRefs")) return result;
        Map<String, Object> copy = new LinkedHashMap<>(result);
        copy.remove("outputVersionRefs");
        return Map.copyOf(copy);
    }

    /**
     * Bind an explicit completion manifest only from the source-supported typed artifact receipt
     * or from the STT branch after transcript finalization is ready to commit atomically.
     */
    static Map<String, Object> completedResultWithOutputManifest(
            JobType jobType,
            Map<String, Object> result,
            MediaArtifact registeredArtifact,
            boolean transcriptCommitReady) {
        return completedResultWithOutputManifest(
                jobType, result, registeredArtifact, transcriptCommitReady, null);
    }

    static Map<String, Object> completedResultWithOutputManifest(
            JobType jobType,
            Map<String, Object> result,
            MediaArtifact registeredArtifact,
            boolean transcriptCommitReady,
            ProviderOutputDescriptor providerOutput) {
        Map<String, Object> completed = new LinkedHashMap<>(result == null ? Map.of() : result);
        completed.remove("outputVersionRefs");
        completed.remove("transcodeResult");
        if (jobType == JobType.TEXT_TO_SPEECH) {
            if (registeredArtifact == null) {
                throw new SynthesizedAudioRegistrationException(
                        "synthesized audio has no runtime-owned artifact registration receipt", null);
            }
            completed.put("outputVersionRefs", List.of(
                    MediaArtifactVersionReference.from(registeredArtifact).canonicalRef()));
        } else if (jobType == JobType.SPEECH_TO_TEXT && transcriptCommitReady) {
            completed.put("outputVersionRefs", List.of());
        } else if (jobType == JobType.TRANSCODE) {
            if (registeredArtifact == null || providerOutput == null
                    || providerOutput.kind() != ProviderOutputKind.DELIVERY_PACKAGE) {
                throw new DeliveryPackageRegistrationException(
                        "TRANSCODE completion requires a typed registered delivery package", null);
            }
            String artifactVersionRef = MediaArtifactVersionReference.from(registeredArtifact).canonicalRef();
            completed.put("outputVersionRefs", List.of(artifactVersionRef));
            completed.put("transcodeResult", Map.of(
                    "operationRef", "media.deliver.transcode",
                    "artifactType", "DELIVERY_PACKAGE",
                    "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", artifactVersionRef)));
        }
        return Map.copyOf(completed);
    }

    /**
     * Select an operation-specific manifest only from the exact target operation tuple persisted on the job.
     * The P1 typed-inline VISION values remain outside both the job result and the persisted attempt observation.
     */
    static Map<String, Object> completedResultWithOutputManifest(
            ProcessingJob persistedJob,
            Map<String, Object> result,
            MediaArtifact registeredArtifact,
            boolean transcriptCommitReady,
            ProviderOutputDescriptor providerOutput) {
        if (isTypedInlineVisionV1(persistedJob)) {
            if (registeredArtifact != null || providerOutput != null) {
                throw new IllegalArgumentException(
                        "typed-inline VISION completion cannot claim a MediaArtifact output");
            }
            return Map.of("outputVersionRefs", List.of());
        }
        Map<String, Object> completed = completedResultWithOutputManifest(
                persistedJob.jobType(), result, registeredArtifact, transcriptCommitReady, providerOutput);
        if (isTypedCrossModal(persistedJob)) {
            if (result == null || !(result.get("outputVersionRefs") instanceof List<?> refs) || refs.size() != 1) {
                throw new IllegalArgumentException("Cross-modal completion requires its validated output version");
            }
            var copy = new LinkedHashMap<>(completed);
            copy.put("outputVersionRefs", List.copyOf(refs));
            return Map.copyOf(copy);
        }
        return completed;
    }

    private static boolean isTypedCrossModal(ProcessingJob job) {
        return job != null && job.jobType() == JobType.MULTIMODAL
                && "media.operation.capability.media-multimodal-analyze-cross-modal".equals(job.canonicalTargetOperationRef())
                && Long.valueOf(1).equals(job.canonicalTargetOperationVersion());
    }

    /** Provider typed-inline VISION values are never copied into the durable attempt observation. */
    static Map<String, Object> providerResultForAttemptPersistence(
            ProcessingJob persistedJob, Map<String, Object> providerResult) {
        if (isTypedInlineVisionV1(persistedJob)) return Map.of();
        return providerResult;
    }

    private static boolean isTypedInlineVisionV1(ProcessingJob persistedJob) {
        return persistedJob != null
                && persistedJob.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(persistedJob.canonicalTargetOperationVersion())
                && VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS.contains(
                        persistedJob.canonicalTargetOperationRef());
    }

    static Set<String> p1VisionTypedInlineV1OperationRefs() {
        return VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS;
    }

    private static ProcessingJob withResultAtSameRevision(
            ProcessingJob job, Map<String, Object> result) {
        return new ProcessingJob(job.jobId(), job.requestId(), job.tenantId(), job.principalId(),
                job.artifactId(), job.jobType(), job.providerId(), job.status(), job.createdAt(),
                job.startedAt(), job.completedAt(), result, job.failureCode(), job.version(),
                job.expectedArtifactVersion(), job.requestFingerprint(), job.canonicalTargetOperationRef(),
                job.canonicalTargetOperationVersion());
    }

    /** Result copy without raw inline audio, so synthesized bytes are never written into a job or attempt row. */
    static Map<String, Object> withoutInlineAudio(Map<String, Object> result) {
        if (result == null || !result.containsKey("audioBytes")) return result;
        Map<String, Object> copy = new LinkedHashMap<>(result);
        copy.remove("audioBytes");
        return Map.copyOf(copy);
    }

    private static Map<String, Object> observationResult(
            Map<String, Object> raw, Map<String, Object> registered) {
        return registered != null ? withoutInlineAudio(registered) : withoutInlineAudio(raw);
    }

    /**
     * Registers synthesized audio as an immutable artifact version through the canonical durable upload path
     * (begin, chunked append, complete) bound to the job's tenant and principal, with lineage that names the text digest,
     * voice and model identity and the exact source version the job ran against. The upload idempotency key is derived
     * from tenant, principal and job id, so a retried finalization resumes the same registration instead of creating a
     * second artifact. Returns the provider result with the inline bytes replaced by the artifact reference; results of
     * other job types pass through unchanged. TTS results without inline audio are rejected because they lack the
     * runtime-owned artifact receipt required by the completion manifest.
     */
    private SynthesizedAudioRegistration registerSynthesizedAudio(
            ProcessingJobRequest request, MediaArtifact source, ProcessingJob job, ProcessingAttempt attempt,
            MediaProcessingProvider provider, Map<String, Object> providerResult) {
        if (request.jobType() != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.TEXT_TO_SPEECH) {
            return new SynthesizedAudioRegistration(providerResult, null);
        }
        try {
            if (providerResult == null || !(providerResult.get("audioBytes") instanceof byte[] audio)) {
                throw new IllegalArgumentException(
                        "TTS completion requires inline audio bytes that the runtime can register as an artifact");
            }
            if (audio.length < 1 || audio.length > config.maximumArtifactBytes()) {
                throw new IllegalArgumentException("synthesized audio is empty or exceeds the artifact ceiling");
            }
            Object declaredType = providerResult.get("audioContentType");
            if (!(declaredType instanceof String contentType) || !SYNTHESIZED_AUDIO_TYPES.contains(contentType)) {
                throw new IllegalArgumentException("synthesized audio declares no supported content type");
            }
            String sha256 = sha256Hex(audio);
            if (providerResult.get("audioSha256") instanceof String declared && !declared.equals(sha256)) {
                throw new IllegalArgumentException("synthesized audio digest does not match the provider receipt");
            }
            Map<String, Object> lineage = new LinkedHashMap<>();
            lineage.put("derivation", "TEXT_TO_SPEECH");
            lineage.put("derivedFromArtifactId", source.artifactId());
            lineage.put("derivedFromArtifactVersion", source.version().value());
            lineage.put("derivedFromArtifactVersionId", source.versionId());
            lineage.put("sourceSha256", source.sha256());
            lineage.put("jobId", job.jobId());
            lineage.put("requestId", request.requestId());
            lineage.put("providerId", provider.providerId());
            lineage.put("providerVersion", provider.providerVersion());
            lineage.put("modelVersion", provider.modelVersion(request.jobType()));
            for (String key : List.of("modelId", "modelKey", "modelSha256", "voice", "textSha256", "audioEncoding",
                    "voiceCloning")) {
                if (providerResult.get(key) instanceof String text && !text.isBlank()) lineage.put(key, text);
            }
            if (providerResult.get("sampleRate") instanceof Number rate) lineage.put("sampleRate", rate.longValue());
            if (providerResult.get("durationMillis") instanceof Number millis) {
                lineage.put("durationMillis", millis.longValue());
            }
            // The derived audio never outlives its source and never carries a lower classification.
            // The store stamps expiry at registration time, so a safety margin keeps it at or before the source's.
            long untilSourceExpiry = Duration.between(Instant.now(), source.expiresAt()).toMillis() - 5_000;
            if (untilSourceExpiry < 1_000) throw new IllegalArgumentException("source artifact is about to expire");
            Duration retention = Duration.ofMillis(Math.min(untilSourceExpiry, Duration.ofDays(30).toMillis()));
            String extension = switch (contentType) {
                case "audio/mpeg" -> "mp3";
                case "audio/ogg" -> "ogg";
                default -> "wav";
            };
            UploadRequest upload = new UploadRequest(request.tenantId(), request.principalId(),
                    "tts-" + job.jobId().replaceAll("[^A-Za-z0-9._-]", "_") + "." + extension, contentType,
                    audio.length, sha256, source.classification(), retention, lineage);
            String idempotencyKey = "tts-output:" + sha256Hex(
                    request.tenantId() + "\u0000" + request.principalId() + "\u0000" + job.jobId());
            String workspaceId = jobStore.lifecycleWorkspaceId(request.tenantId(), job.jobId()).orElse(null);
            requireCurrentWorkloadDelegationBeforeArtifactEffect(job, attempt);
            UploadSession session = beginUploadInternal(
                    upload, idempotencyKey, request.correlationId(), false, workspaceId);
            if (session.status() == UploadStatus.OPEN) {
                int chunk = Math.max(1, config.maximumChunkBytes());
                int index = 0;
                for (int offset = 0; offset < audio.length; offset += chunk, index++) {
                    byte[] part = java.util.Arrays.copyOfRange(audio, offset, Math.min(audio.length, offset + chunk));
                    appendChunkInternal(request.tenantId(), request.principalId(), session.uploadId(), index, part);
                }
            }
            requireCurrentWorkloadDelegationBeforeArtifactEffect(job, attempt);
            MediaArtifact registered = completeUploadInternal(request.tenantId(), request.principalId(),
                    session.uploadId());
            if (!registered.sha256().equals(sha256)) {
                throw new IllegalStateException("registered artifact digest does not match the synthesized audio");
            }
            Map<String, Object> result = new LinkedHashMap<>(providerResult);
            result.remove("audioBytes");
            result.put("audioArtifactRef", "urn:ghatana:media-artifact:" + registered.artifactId());
            result.put("audioArtifactId", registered.artifactId());
            result.put("audioArtifactVersion", registered.version().value());
            result.put("audioArtifactVersionId", registered.versionId());
            result.put("audioArtifactSha256", registered.sha256());
            return new SynthesizedAudioRegistration(Map.copyOf(result), registered);
        } catch (WorkloadDelegationLostBeforeArtifactEffectException authorityLost) {
            throw authorityLost;
        } catch (RuntimeException failure) {
            throw new SynthesizedAudioRegistrationException(
                    "synthesized audio could not be registered as an artifact", failure);
        }
    }

    /**
     * Exports a provider's exact committed DELIVERY_PACKAGE receipt through a bounded private file and then
     * registers it through the canonical Media upload path. The attempt-derived idempotency key and absolute
     * expiry make retries stable; restart finalization remains closed without ingress-minted source authority.
     */
    DeliveryPackageRegistration registerDeliveryPackage(
            ProcessingJobRequest request, MediaArtifact source, ProcessingJob job, ProcessingAttempt attempt,
            MediaProcessingProvider provider, Map<String, Object> providerResult,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        return registerDeliveryPackage(request, source, job, attempt, provider, providerResult,
                sourceAuthorization, authenticated, null);
    }

    DeliveryPackageRegistration registerDeliveryPackage(
            ProcessingJobRequest request, MediaArtifact source, ProcessingJob job, ProcessingAttempt attempt,
            MediaProcessingProvider provider, Map<String, Object> providerResult,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            CanonicalTranscodeExecution transcodeExecution) {
        if (request.jobType() != JobType.TRANSCODE) {
            return new DeliveryPackageRegistration(providerResult, null, null);
        }
        long maximumOutputBytes = config.maximumArtifactBytes();
        if (MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())) {
            ReservationFacts facts = jobStore.findTranscodeReservationFacts(job.tenantId(), job.jobId())
                    .orElseThrow(() -> new DeliveryPackageRegistrationException(
                            "typed transcode reservation is unavailable for output registration", null));
            MediaTranscodeSubmissionSnapshot snapshot = jobStore.findTranscodeSubmissionSnapshot(
                            job.tenantId(), job.jobId())
                    .orElseThrow(() -> new DeliveryPackageRegistrationException(
                            "typed transcode acceptance snapshot is unavailable for output registration", null));
            requireCurrentTranscodeProfileForOutput(job, transcodeExecution, authenticated, snapshot, facts);
            maximumOutputBytes = Math.min(maximumOutputBytes, facts.maximumOutputBytes());
        }
        java.nio.file.Path staged = null;
        String attemptId = null;
        MediaRuntimeContracts.UploadBeginResult outputBegin = null;
        try {
            if (attempt == null) {
                throw new IllegalStateException("TRANSCODE delivery output requires a persisted provider attempt");
            }
            ProcessingAttempt persisted = jobStore.findProcessingAttempt(
                            job.tenantId(), job.jobId(), attempt.attemptNumber())
                    .orElseThrow(() -> new IllegalStateException("exact persisted provider attempt is unavailable"));
            if (!attempt.query().equals(persisted.query()) || !persisted.requestId().equals(request.requestId())
                    || !persisted.providerId().equals(provider.providerId())) {
                throw new IllegalStateException("persisted provider attempt does not match the live dispatch");
            }
            JobAttempt storedAttempt = jobStore.latestAttempt(job.tenantId(), job.jobId())
                    .filter(value -> value.attemptNumber() == persisted.attemptNumber())
                    .filter(value -> value.requestId().equals(persisted.requestId()))
                    .filter(value -> value.providerId().equals(persisted.providerId()))
                    .filter(value -> value.fencingToken() == persisted.fencingToken())
                    .orElseThrow(() -> new IllegalStateException("persisted attempt creation time is unavailable"));

            MediaArtifact currentSource = artifactStore.artifact(
                            request.tenantId(), source.artifactId(), source.version())
                    .filter(value -> value.principalId().equals(request.principalId()))
                    .filter(value -> value.versionId().equals(source.versionId()))
                    .filter(value -> value.sha256().equals(source.sha256()))
                    .filter(value -> value.expiresAt().isAfter(clock.instant()))
                    .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "SOURCE_ARTIFACT"));
            requireCurrentSourceAuthorization(
                    request, currentSource, provider, sourceAuthorization, authenticated);

            final MessageDigest outputDigest;
            try {
                outputDigest = MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new java.io.IOException("SHA-256 is unavailable", impossible);
            }
            staged = privateProviderOutputStagingFile();
            ProviderOutputDescriptor descriptor;
            BoundedDigestOutputStream bounded;
            try (java.io.OutputStream file = java.nio.file.Files.newOutputStream(
                         staged, java.nio.file.StandardOpenOption.WRITE,
                         java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                bounded = new BoundedDigestOutputStream(file, maximumOutputBytes, outputDigest);
                Optional<ProviderOutputDescriptor> exported = provider.copyCommittedOutput(
                        persisted.query(), bounded, maximumOutputBytes);
                bounded.flush();
                if (exported.isEmpty()) {
                    throw new IllegalStateException("provider has no verified committed delivery package");
                }
                descriptor = exported.orElseThrow();
            }
            String verifiedSha256 = java.util.HexFormat.of().formatHex(outputDigest.digest());
            if (descriptor.kind() != ProviderOutputKind.DELIVERY_PACKAGE
                    || descriptor.byteCount() != bounded.bytesWritten()
                    || descriptor.byteCount() != java.nio.file.Files.size(staged)
                    || !descriptor.sha256().equals(verifiedSha256)
                    || descriptor.byteCount() > maximumOutputBytes) {
                throw new IllegalStateException("provider delivery package failed bounded byte verification");
            }
            String extension = switch (descriptor.contentType()) {
                case "audio/flac" -> "flac";
                case "audio/wav" -> "wav";
                default -> throw new IllegalArgumentException("unsupported TRANSCODE delivery package content type");
            };

            Instant sourceExpiry = currentSource.expiresAt();
            Instant attemptExpiry = storedAttempt.createdAt().plus(Duration.ofDays(7));
            Instant absoluteExpiry = descriptor.expiresAt().isBefore(sourceExpiry)
                    ? descriptor.expiresAt() : sourceExpiry;
            if (attemptExpiry.isBefore(absoluteExpiry)) absoluteExpiry = attemptExpiry;
            absoluteExpiry = Instant.ofEpochMilli(absoluteExpiry.toEpochMilli());
            Instant now = clock.instant();
            if (!absoluteExpiry.isAfter(now)) {
                throw new IllegalStateException("delivery package absolute expiry is not in the future");
            }
            Duration stableRetention = Duration.between(storedAttempt.createdAt(), absoluteExpiry);
            stableRetention = Duration.ofMillis(stableRetention.toMillis());
            if (stableRetention.isNegative() || stableRetention.isZero()) {
                throw new IllegalStateException("delivery package absolute retention is invalid");
            }

            attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    persisted.tenantId(), persisted.jobId(), persisted.attemptNumber());
            Map<String, Object> lineage = new LinkedHashMap<>();
            lineage.put("derivation", "TRANSCODE");
            lineage.put("derivedFromArtifactId", currentSource.artifactId());
            lineage.put("derivedFromArtifactVersion", currentSource.version().value());
            lineage.put("derivedFromArtifactVersionId", currentSource.versionId());
            lineage.put("sourceSha256", currentSource.sha256());
            lineage.put("jobId", job.jobId());
            lineage.put("requestId", request.requestId());
            lineage.put("attemptId", attemptId);
            lineage.put("providerId", provider.providerId());
            lineage.put("providerVersion", provider.providerVersion());
            lineage.put("modelVersion", provider.modelVersion(request.jobType()));
            lineage.put("providerOperationId", persisted.providerOperationId());
            lineage.put("providerReceiptId", persisted.providerReceiptId());
            lineage.put("contentType", descriptor.contentType());
            lineage.put("byteCount", descriptor.byteCount());
            lineage.put("sha256", descriptor.sha256());
            UploadRequest upload = new UploadRequest(request.tenantId(), request.principalId(),
                    "transcode-" + job.jobId().replaceAll("[^A-Za-z0-9._-]", "_")
                            + "-attempt-" + persisted.attemptNumber() + "." + extension,
                    descriptor.contentType(), descriptor.byteCount(), descriptor.sha256(),
                    currentSource.classification(), stableRetention, lineage, absoluteExpiry);
            // A provider copy can take long enough for source rights or policy to change. Revalidate
            // after the private copy is verified and before creating canonical upload state.
            requireCurrentSourceAuthorization(
                    request, currentSource, provider, sourceAuthorization, authenticated);
            if (transcodeExecution != null) {
                requireCurrentTranscodeProfileForOutput(job, transcodeExecution, authenticated);
            }
            requireCurrentWorkloadDelegationBeforeArtifactEffect(job, attempt);
            String idempotencyKey = "transcode-output:" + sha256Hex(attemptId);
            String workspaceId = jobStore.lifecycleWorkspaceId(request.tenantId(), job.jobId()).orElse(null);
            outputBegin = beginUploadInternalWithDisposition(
                    upload, idempotencyKey, request.correlationId(), true, workspaceId);
            UploadSession session = outputBegin.session();
            if (!session.expiresAt().equals(absoluteExpiry)) {
                throw new IllegalStateException("replayed output registration has a different absolute expiry");
            }
            if (session.status() == UploadStatus.OPEN) {
                int chunkLimit = Math.max(1, config.maximumChunkBytes());
                try (java.io.InputStream input = java.nio.file.Files.newInputStream(staged)) {
                    int index = 0;
                    byte[] buffer = new byte[chunkLimit];
                    for (int read; (read = input.read(buffer)) != -1; index++) {
                        if (read == 0) continue;
                        appendChunkInternal(request.tenantId(), request.principalId(), session.uploadId(), index,
                                java.util.Arrays.copyOf(buffer, read));
                    }
                }
            }
            // Upload staging is durable; bind artifact publication to a current decision as well.
            requireCurrentSourceAuthorization(
                    request, currentSource, provider, sourceAuthorization, authenticated);
            if (transcodeExecution != null) {
                requireCurrentTranscodeProfileForOutput(job, transcodeExecution, authenticated);
            }
            requireCurrentWorkloadDelegationBeforeArtifactEffect(job, attempt);
            MediaArtifact registered = completeUploadInternal(
                    request.tenantId(), request.principalId(), session.uploadId());
            if (!registered.tenantId().equals(request.tenantId())
                    || !registered.principalId().equals(request.principalId())
                    || !registered.contentType().equals(descriptor.contentType())
                    || !registered.classification().equals(currentSource.classification())
                    || registered.sizeBytes() != descriptor.byteCount()
                    || !registered.sha256().equals(descriptor.sha256())
                    || !registered.expiresAt().equals(absoluteExpiry)
                    || !attemptId.equals(registered.metadata().get("attemptId"))) {
                throw new IllegalStateException("canonical artifact registration does not match the exact delivery package");
            }
            return new DeliveryPackageRegistration(providerResult, registered, descriptor);
        } catch (DeliveryPackageRegistrationException failure) {
            abortFailedDeliveryUpload(request, attemptId, outputBegin, job.jobId(), failure);
            throw failure;
        } catch (WorkloadDelegationLostBeforeArtifactEffectException authorityLost) {
            abortFailedDeliveryUpload(request, attemptId, outputBegin, job.jobId(), authorityLost);
            throw authorityLost;
        } catch (Exception failure) {
            abortFailedDeliveryUpload(request, attemptId, outputBegin, job.jobId(), failure);
            throw new DeliveryPackageRegistrationException(
                    "TRANSCODE delivery package could not be verified and registered", failure);
        } finally {
            if (staged != null) {
                try {
                    java.nio.file.Files.deleteIfExists(staged);
                } catch (java.io.IOException cleanupFailure) {
                    audit.error("MEDIA_PROVIDER_OUTPUT_STAGING_CLEANUP_FAILED jobId={} failureType={}",
                            job.jobId(), cleanupFailure.getClass().getSimpleName());
                }
            }
        }
    }

    private void abortFailedDeliveryUpload(
            ProcessingJobRequest request, String attemptId, MediaRuntimeContracts.UploadBeginResult begin,
            String jobId, Exception registrationFailure) {
        if (begin == null || !begin.created() || attemptId == null) return;
        try {
            if (!artifactStore.abortDeliveryPackage(
                    request.tenantId(), request.principalId(), begin.session().uploadId(), attemptId)) {
                registrationFailure.addSuppressed(new IllegalStateException(
                        "exact private TRANSCODE delivery upload abort was not confirmed"));
                audit.error("MEDIA_DELIVERY_UPLOAD_ABORT_UNCONFIRMED jobId={} uploadId={}",
                        jobId, begin.session().uploadId());
            }
        } catch (RuntimeException abortFailure) {
            registrationFailure.addSuppressed(abortFailure);
            audit.error("MEDIA_DELIVERY_UPLOAD_ABORT_FAILED jobId={} uploadId={} failureType={}",
                    jobId, begin.session().uploadId(), abortFailure.getClass().getSimpleName());
        }
    }

    private void requireCurrentTranscodeProfileForOutput(
            ProcessingJob job, CanonicalTranscodeExecution execution,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (execution == null) {
            throw new DeliveryPackageRegistrationException(
                    "accepted profile decision is unavailable for typed transcode output", null);
        }
        ReservationFacts facts = jobStore.findTranscodeReservationFacts(job.tenantId(), job.jobId())
                .orElseThrow(() -> new DeliveryPackageRegistrationException(
                        "typed transcode reservation is unavailable for output registration", null));
        MediaTranscodeSubmissionSnapshot snapshot = jobStore.findTranscodeSubmissionSnapshot(
                        job.tenantId(), job.jobId())
                .orElseThrow(() -> new DeliveryPackageRegistrationException(
                        "typed transcode acceptance snapshot is unavailable for output registration", null));
        requireCurrentTranscodeProfileForOutput(job, execution, authenticated, snapshot, facts);
    }

    private void requireCurrentTranscodeProfileForOutput(
            ProcessingJob job, CanonicalTranscodeExecution execution,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts facts) {
        try {
            execution.snapshot().requireJobBinding(job);
            snapshot.requireJobBinding(job);
            if (!snapshot.sameSubmission(execution.snapshot()) || !facts.equals(execution.reservation())) {
                throw new IllegalStateException("typed transcode acceptance changed during output registration");
            }
            if (transcodeProfileAuthority == null || !transcodeProfileAuthority.ready()) {
                throw new IllegalStateException("current transcode profile authority is unavailable");
            }
            var current = transcodeProfileAuthority.revalidate(
                    execution.profileDecision(), snapshot.inputs(), authenticated);
            if (!sameProfileApproval(current, execution.profileDecision(), snapshot.inputs(), clock.instant())
                    || !currentTranscodeProfileMatches(current, snapshot, facts)) {
                throw new IllegalStateException("current profile decision no longer matches accepted authority");
            }
        } catch (DeliveryPackageRegistrationException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new DeliveryPackageRegistrationException(
                    "current profile and destination approval is unavailable for output registration", failure);
        }
    }

    private static java.nio.file.Path privateProviderOutputStagingFile() throws java.io.IOException {
        String prefix = "media-provider-output-" + UUID.randomUUID() + "-";
        try {
            return java.nio.file.Files.createTempFile(prefix, ".stage",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException unsupportedPosixPermissions) {
            return java.nio.file.Files.createTempFile(prefix, ".stage");
        }
    }

    private static final class BoundedDigestOutputStream extends java.io.FilterOutputStream {
        private final long maximumBytes;
        private final MessageDigest digest;
        private long bytesWritten;

        private BoundedDigestOutputStream(java.io.OutputStream target, long maximumBytes, MessageDigest digest) {
            super(target);
            this.maximumBytes = maximumBytes;
            this.digest = digest;
        }

        @Override public void write(int value) throws java.io.IOException {
            reserve(1);
            out.write(value);
            digest.update((byte) value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
            reserve(length);
            out.write(bytes, offset, length);
            digest.update(bytes, offset, length);
        }

        long bytesWritten() { return bytesWritten; }

        private void reserve(int length) throws java.io.IOException {
            if (length < 0 || bytesWritten > maximumBytes - length) {
                throw new java.io.IOException("provider delivery package exceeded the artifact byte ceiling");
            }
            bytesWritten += length;
        }
    }

    private static String sha256Hex(byte[] value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String sha256Hex(String value) {
        return sha256Hex(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Builds the exact STT transcript candidate after a fresh source authorization check. */
    private Map.Entry<com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft, String>
    speechTranscriptFinalization(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            ProcessingJob job,
            ProviderSubmission submission,
            MediaProcessingProvider provider,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (transcriptStore == null || sourceAuthorization == null) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "TRANSCRIPT_FINALIZATION",
                    "atomic transcript finalization is unavailable");
        }
        Object observations = submission.result().get("semanticObservations");
        if (!(observations instanceof Map<?, ?> observed)) {
            throw new IllegalStateException("successful STT result has no semantic transcript observation");
        }
        Object response = observed.get("transcriptResponse");
        if (!(response instanceof Map<?, ?> transcript)) {
            throw new IllegalStateException("successful STT result has no transcript response");
        }
        // This check is deliberately adjacent to the atomic commit call. The transcript store
        // then revalidates the persisted attempt and source authorization binding in its tx.
        requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization, authenticated);
        String transcriptText = String.valueOf(transcript.get("transcriptText"));
        String transcriptVersionRef = String.valueOf(transcript.get("transcriptVersionRef"));
        List<com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptSegment> segments =
                transcript.containsKey("segments")
                        ? com.ghatana.media.runtime.MediaTranscriptContracts.segmentsFromParameterValue(
                                transcript.get("segments"))
                        : com.ghatana.media.runtime.MediaTranscriptContracts.sourceClockSpan(
                                submission.result(), artifact.metadata(),
                                sourceAuthorization.sourceClockEvidenceRef(), transcriptText);
        MediaSpeechToTextAdmission.Request speech = speechRequest(request);
        String consentId = sourceAuthorization.consentDecisionId().isBlank()
                ? "NOT_APPLICABLE_HUMAN_CONSENT" : sourceAuthorization.consentDecisionId();
        var draft = new com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft(
                request.tenantId(), request.principalId(), "transcript:" + job.jobId(),
                artifact.artifactId(), artifact.version().value(), artifact.sha256(), job.jobId(),
                speech.profileId(), provider.providerId(), provider.modelVersion(request.jobType()),
                speech.languageTag(), "milliseconds", transcriptText, consentId,
                sourceAuthorization.rightsDecisionId(), sourceAuthorization.policyVersion(),
                "urn:media:purpose:" + request.governanceContext().purpose(),
                request.governanceContext().purpose(), segments);
        return Map.entry(draft, transcriptVersionRef);
    }

    /** The provider may wait after handoff. Bind the copy to the exact version and check again
     * after private staging so a revocation during the read exposes no bytes. */
    MediaArtifactContentReader localTranscodeSourceReader(
            ProcessingJobRequest request, MediaArtifact artifact, MediaProcessingProvider provider,
            ProcessingAttempt attempt, Cancellation cancellation, ProcessingContext.MonotonicDeadline budget,
            Evidence sourceAuthorization, AuthenticatedPrincipal authenticated) {
        if (config.productionLike() || request.jobType() != JobType.TRANSCODE || sourceAuthorization == null
                || provider.processingBoundary() != ProcessingBoundary.LOCAL) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "TRANSCODE_SOURCE");
        }
        Runnable check = () -> {
            cancellation.throwIfCancelled();
            if (workloadDelegation != null) {
                requireCurrentWorkloadDelegation(jobForWorkloadAttempt(attempt), attempt.attemptNumber());
            }
            requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization, authenticated);
            cancellation.throwIfCancelled();
            if (budget.expired()) throw new CancellationException("transcode source deadline expired");
        };
        return (target, maxBytes) -> {
            check.run();
            beginArtifactCopy();
            try {
                return copyVerifiedArtifactContentRegistered(request.tenantId(), request.principalId(),
                        artifact.artifactId(), artifact.version(), target, maxBytes, check, artifact)
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "TRANSCODE_SOURCE"));
            } finally {
                endArtifactCopy();
            }
        };
    }

    private CompletableFuture<ProcessingOutcome> dispatchProcessing(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            List<MediaProcessingProvider> providers,
            int index,
            ProcessingAttempt attempt,
            Cancellation cancellation,
            java.util.concurrent.atomic.AtomicReference<CompletableFuture<Map<String, Object>>> active,
            Instant jobDeadline,
            ProcessingContext.MonotonicDeadline jobBudget,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        MediaProcessingProvider provider = providers.get(index);
        final ConsentDecision consent;
        final CompletableFuture<Map<String, Object>> raw;
        boolean providerHandoffStarted = false;
        final java.util.concurrent.atomic.AtomicReference<ProviderSubmission> submission =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            // Local transcode context construction has no external consent call or source read.
            // Keep the fresh check at provider handoff below and revalidate each deferred copy.
            boolean localTranscode = !config.productionLike() && request.jobType() == JobType.TRANSCODE
                    && sourceAuthorization != null && provider.processingBoundary() == ProcessingBoundary.LOCAL;
            if (!localTranscode) {
                requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization, authenticated);
            }
            consent = consentFor(
                    request.tenantId(), request.principalId(), request.governanceContext(),
                    "job:" + request.jobType().name(), provider.processingBoundary(),
                    provider.processingRegion(), provider.providerDataRetention());
            if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                requireExternalEffectAuthorization(request.governanceContext(), consent,
                        provider.processingRegion(), provider.providerDataRetention(),
                        artifact.classification(), requestsBiometricProcessing(request.parameters()));
            }
            MediaArtifactContentReader sourceContentReader = localTranscode
                    ? localTranscodeSourceReader(request, artifact, provider, attempt, cancellation, jobBudget,
                            sourceAuthorization, authenticated)
                    : (target, maxBytes) -> {
                requireCurrentSttLanguageQualification(request, provider);
                if (workloadDelegation != null) {
                    requireCurrentWorkloadDelegation(jobForWorkloadAttempt(attempt), attempt.attemptNumber());
                }
                if (WAVE2_SOURCE_RIGHTS_JOB_TYPES.contains(request.jobType())) {
                    requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization,
                            authenticated);
                } else if (config.productionLike()) {
                    throw new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "SOURCE_ARTIFACT",
                            "authoritative source rights resolver is unavailable");
                }
                ConsentDecision currentConsent = consentFor(
                        request.tenantId(), request.principalId(), request.governanceContext(),
                        "source-read:" + request.jobType().name(), provider.processingBoundary(),
                        provider.processingRegion(), provider.providerDataRetention());
                if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                    requireExternalEffectAuthorization(request.governanceContext(), currentConsent,
                            provider.processingRegion(), provider.providerDataRetention(),
                            artifact.classification(), requestsBiometricProcessing(request.parameters()));
                }
                return copyVerifiedArtifactContent(request.tenantId(), request.principalId(), artifact.artifactId(),
                                artifact.version(), target, maxBytes, () -> {
                                    if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                                        ConsentDecision latestConsent = consentFor(
                                                request.tenantId(), request.principalId(), request.governanceContext(),
                                                "source-read:" + request.jobType().name(),
                                                provider.processingBoundary(), provider.processingRegion(),
                                                provider.providerDataRetention());
                                        requireExternalEffectAuthorization(request.governanceContext(), latestConsent,
                                                provider.processingRegion(), provider.providerDataRetention(),
                                                artifact.classification(),
                                                requestsBiometricProcessing(request.parameters()));
                                    }
                                })
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE,
                                "SOURCE_ARTIFACT"));
            };
            ProcessingContext context = new ProcessingContext(
                    request, artifact, cancellation, consent, sourceContentReader, sourceAuthorization,
                    new RuntimeChildJobDispatcher(request, authenticated, attempt, artifact, () -> {
                        cancellation.throwIfCancelled();
                        if (jobBudget.expired() || sourceAuthorization == null) {
                            throw new SecurityException("Missing current multimodal source authority");
                        }
                        requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization, authenticated);
                    }), jobDeadline, jobBudget);
            // Rights, Shared policy, source digest, and provider binding are refreshed at the
            // effect boundary. The source reader repeats this check before each content copy.
            requireCurrentSourceAuthorization(request, artifact, provider, sourceAuthorization,
                    authenticated);
            if (jobBudget.expired()) {
                throw new PreDispatchDeadlineExceededException();
            }
            if (workloadDelegation != null) {
                requireCurrentWorkloadDelegation(jobForWorkloadAttempt(attempt), attempt.attemptNumber());
            }
            requireCurrentSttLanguageQualification(request, provider);
            requireProviderHandoffOpen(cancellation, jobBudget, closed.get());
            providerHandoffStarted = true;
            if (attempt == null) {
                raw = java.util.Objects.requireNonNull(provider.process(context),
                        "Media provider returned a null future");
            } else {
                CompletableFuture<ProviderSubmission> typed = java.util.Objects.requireNonNull(
                        provider.processAttempt(context, ProviderAttemptContext.from(attempt)),
                        "Media provider returned a null typed submission future");
                raw = typed.thenApply(value -> {
                    ProviderSubmission checked = java.util.Objects.requireNonNull(value,
                            "Media provider returned a null typed submission");
                    submission.set(checked);
                    return checked.result();
                });
                raw.whenComplete((ignored, failure) -> {
                    if (raw.isCancelled()) typed.cancel(true);
                });
            }
        } catch (RuntimeException failure) {
            if (!providerHandoffStarted && isPreDispatchNoEffect(failure)) {
                return CompletableFuture.failedFuture(new PreDispatchNoEffectException(failure));
            }
            if (providerHandoffStarted && provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                return CompletableFuture.failedFuture(new ProviderHandoffFailure(failure));
            }
            if (failure instanceof SecurityException) return CompletableFuture.failedFuture(failure);
            return fallbackOrFail(
                    request, artifact, providers, index, attempt, cancellation, active, provider, failure,
                    jobDeadline, jobBudget, sourceAuthorization, authenticated);
        }
        active.set(raw);
        io.micrometer.core.instrument.Timer.Sample providerSample = workflowMetrics.startTimer();
        long remainingMillis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(Math.max(0, jobBudget.remainingNanos())));
        CompletableFuture<Map<String, Object>> timed = raw.copy()
                .orTimeout(remainingMillis, TimeUnit.MILLISECONDS);
        CompletableFuture<ProcessingOutcome> result = new CompletableFuture<>();
        timed.whenComplete((value, failure) -> {
            workflowMetrics.stopTimer(providerSample, MediaWorkflowMetrics.Stage.PROVIDER);
            if (result.isDone()) return;
            ProviderSubmission completedSubmission = submission.get();
            if (completedSubmission != null
                    && (failure != null || cancellation.cancelled() || jobBudget.expired())) {
                // Carry exact typed finality to the terminal writer even if cancellation or
                // the timeout future wins the race. The finalization fence will keep late
                // success UNKNOWN without discarding definitive provider evidence.
                result.complete(new ProcessingOutcome(
                        provider, consent, completedSubmission.result(), completedSubmission));
                return;
            }
            if (failure == null) {
                if (cancellation.cancelled()) {
                    result.completeExceptionally(new java.util.concurrent.CancellationException(
                            "Provider completed after Media job cancellation"));
                    return;
                }
                if (jobBudget.expired()) {
                    cancellation.cancel();
                    result.completeExceptionally(new TimeoutException(
                            "Provider completed after the Media job deadline"));
                    return;
                }
                result.complete(new ProcessingOutcome(
                        provider, consent, Map.copyOf(value == null ? Map.of() : value), submission.get()));
                return;
            }
            Throwable cause = unwrap(failure);
            if (cause instanceof TimeoutException) {
                cancellation.cancel();
                raw.cancel(true);
            }
            if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                cause = new ProviderHandoffFailure(cause);
            }
            fallbackOrFail(request, artifact, providers, index, attempt, cancellation, active, provider, cause,
                    jobDeadline, jobBudget, sourceAuthorization, authenticated)
                    .whenComplete((next, nextFailure) -> {
                        if (nextFailure == null) result.complete(next);
                        else result.completeExceptionally(unwrap(nextFailure));
                    });
        });
        result.whenComplete((ignored, ignoredFailure) -> {
            if (result.isCancelled()) {
                timed.cancel(true);
                raw.cancel(true);
            }
        });
        return result;
    }

    /**
     * Child-dispatch boundary bound to the exact authenticated parent principal. Children
     * run through the identical authenticated submission path — per-child admission,
     * idempotency, fencing and outbox — and can never escape the verified credential or
     * dispatch a nested multimodal operation.
     */
    private final class RuntimeChildJobDispatcher
            implements com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher {
        private final ProcessingJobRequest parent;
        private final MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated;
        private final ProviderAttemptContext parentAttempt;
        private final MediaArtifact source;
        private final Runnable requireSourceRights;

        private RuntimeChildJobDispatcher(
                ProcessingJobRequest parent,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
                ProcessingAttempt parentAttempt, MediaArtifact source, Runnable requireSourceRights) {
            this.source = source;
            this.requireSourceRights = requireSourceRights;
            this.parent = java.util.Objects.requireNonNull(parent, "parent");
            this.authenticated = java.util.Objects.requireNonNull(authenticated, "authenticated");
            this.parentAttempt = parentAttempt == null ? null : ProviderAttemptContext.from(parentAttempt);
        }

        @Override
        public Optional<MediaSourceAuthorizationContracts.AuthenticatedPrincipal> authenticatedPrincipal() {
            return Optional.of(authenticated);
        }

        @Override
        public CrossModalUpload beginCrossModalResult(UploadRequest upload, String key, ProviderAttemptContext attempt,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor, Runnable requireCurrentProfile) {
            ensureOpen();
            if (parentAttempt == null || !parentAttempt.equals(attempt) || !authenticated.equals(actor)
                    || parent.jobType() != JobType.MULTIMODAL
                    || !"media.operation.capability.media-multimodal-analyze-cross-modal".equals(
                            parent.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(parent.canonicalTargetOperationVersion())
                    || !authenticated.tenantId().equals(upload.tenantId())
                    || !authenticated.principalId().equals(upload.principalId())
                    || !source.classification().equals(upload.classification())
                    || !isCrossModalOutput(upload.metadata()) || !"application/json".equals(upload.contentType())
                    || !MediaArtifactVersionReference.from(source).canonicalRef().equals(upload.metadata().get("sourceRef"))
                    || !attempt.jobId().equals(upload.metadata().get("parentJobId"))
                    || !attempt.requestFingerprint().equals(upload.metadata().get("attemptRequestFingerprint"))
                    || !("mm-result:" + sha256Hex(attempt.jobId() + "\u0000" + attempt.requestFingerprint())).equals(key)
                    || upload.expectedSizeBytes() > config.maximumArtifactBytes()) {
                throw new SecurityException("Cross-modal registration does not match the authenticated dispatch");
            }
            String tenant = actor.tenantId();
            String principal = actor.principalId();
            String workspace = jobStore.lifecycleWorkspaceId(tenant, attempt.jobId())
                    .filter(id -> !id.isBlank()).orElseThrow(() -> new SecurityException("Missing parent workspace"));
            Runnable guard = () -> {
                ensureOpen();
                requireCurrentProfile.run();
                var job = jobStore.find(tenant, attempt.jobId())
                        .filter(j -> j.status() == JobStatus.RUNNING && j.jobType() == JobType.MULTIMODAL
                                && j.tenantId().equals(tenant) && j.principalId().equals(principal)
                                && j.jobId().equals(attempt.jobId()) && j.requestId().equals(attempt.requestId())
                                && j.requestFingerprint().equals(upload.metadata().get("requestFingerprint"))
                                && j.requestFingerprint().matches("sha256:[0-9a-f]{64}")
                                && j.artifactId().equals(source.artifactId())
                                && j.expectedArtifactVersion().equals(source.version().value())
                                && parent.canonicalTargetOperationRef().equals(j.canonicalTargetOperationRef())
                                && parent.canonicalTargetOperationVersion().equals(j.canonicalTargetOperationVersion()))
                        .orElseThrow(() -> new SecurityException("Cross-modal parent is no longer running"));
                var persisted = jobStore.findProcessingAttempt(tenant, job.jobId(), attempt.attemptNumber())
                        .filter(a -> ProviderAttemptContext.from(a).equals(attempt)
                                && !a.providerOperationId().isBlank() && !a.providerReceiptId().isBlank()
                                && job.providerId().equals(a.providerId()) && a.finality() == AttemptFinality.UNKNOWN)
                        .orElseThrow(() -> new SecurityException("Cross-modal attempt is no longer current"));
                jobStore.latestAttempt(tenant, job.jobId())
                        .filter(a -> a.attemptNumber() == attempt.attemptNumber()
                                && a.fencingToken() == attempt.fencingToken()
                                && a.requestId().equals(attempt.requestId()) && a.providerId().equals(job.providerId())
                                // Ordinary provider attempts retain DISPATCH_INTENT until final observation.
                                // The exact prepared receipt above binds this live dispatch to its durable intent.
                                && (a.status() == JobAttemptStatus.DISPATCH_INTENT
                                    || a.status() == JobAttemptStatus.DISPATCHED || a.status() == JobAttemptStatus.RUNNING))
                        .orElseThrow(() -> new SecurityException("Cross-modal attempt was superseded"));
                if (!workspace.equals(jobStore.lifecycleWorkspaceId(tenant, job.jobId()).orElse(null))
                        || !workspace.equals(artifactWorkspaceId(tenant, principal,
                                source.artifactId(), source.versionId()).orElse(null))
                        || clock.instant().plus(upload.retention()).isAfter(source.expiresAt())) {
                    throw new SecurityException("Cross-modal workspace or source retention mismatch");
                }
                requireCurrentWorkloadDelegationBeforeArtifactEffect(job, persisted);
                requireSourceRights.run();
            };
            guard.run();
            var session = artifactStore.beginCrossModalResult(upload, key,
                    acceptedEventClassification(upload.classification()), requireOriginCorrelationId(parent.correlationId()),
                    workspace, attempt).session();
            String id = session.uploadId();
            if (!workspace.equals(uploadWorkspaceId(tenant, principal, id).orElse(null))
                    || !upload.metadata().equals(session.metadata()) || !tenant.equals(session.tenantId())
                    || !principal.equals(session.principalId())) throw new SecurityException("Upload workspace mismatch");
            return new CrossModalUpload() {
                @Override public UploadSession session() { return session; }
                @Override public UploadSession append(int index, byte[] bytes) {
                    guard.run();
                    return appendChunkInternal(tenant, principal, id, index, bytes);
                }
                @Override public MediaArtifact complete() {
                    if (!workspace.equals(uploadWorkspaceId(tenant, principal, id).orElse(null))) {
                        throw new SecurityException("Upload workspace is no longer current");
                    }
                    guard.run();
                    MediaArtifact stored = artifactStore.completeCrossModalResult(tenant, principal, id,
                            acceptedEventClassification(upload.classification()), workspace, attempt).artifact();
                    if (!workspace.equals(artifactWorkspaceId(tenant, principal,
                            stored.artifactId(), stored.versionId()).orElse(null))
                            || stored.expiresAt().isAfter(source.expiresAt())) {
                        throw new SecurityException("Registered cross-modal result scope mismatch");
                    }
                    return stored;
                }
            };
        }

        @Override
        public ProcessingJob submitChild(ProcessingJobRequest childRequest) {
            ensureOpen();
            java.util.Objects.requireNonNull(childRequest, "childRequest");
            if (!childRequest.tenantId().equals(authenticated.tenantId())
                    || !childRequest.principalId().equals(authenticated.principalId())
                    || !childRequest.tenantId().equals(parent.tenantId())
                    || !childRequest.principalId().equals(parent.principalId())) {
                throw new SecurityException(
                        "Media child job does not match the authenticated parent principal");
            }
            if (childRequest.jobType()
                    == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                        "nested multimodal child operations are not admitted");
            }
            if (!matchesDeclaredMultimodalChildRequest(parent, childRequest)) {
                throw new MediaCapabilityNotAdmittedException(
                        MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL",
                        "child job does not match a declared multimodal operation child");
            }
            var spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(parent);
            var declaredChild = spec.children().stream()
                    .filter(child -> com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                            .childRequestId(parent.requestId(), child.childKey()).equals(childRequest.requestId()))
                    .findFirst().orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL_CHILD"));
            MediaArtifactVersionReference exactChild = null;
            if ("media.operation.capability.media-multimodal-analyze-cross-modal".equals(spec.operationRef())) {
                String versionId = spec.children().stream()
                        .filter(child -> com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                                .childRequestId(parent.requestId(), child.childKey()).equals(childRequest.requestId()))
                        .findFirst().flatMap(child -> spec.boundChildVersionId(child.childKey()))
                        .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "MULTIMODAL_CHILD_SOURCE"));
                exactChild = new MediaArtifactVersionReference(childRequest.artifactId(), versionId);
            }
            MediaArtifact childSource = exactChild != null
                    ? artifact(childRequest.tenantId(), childRequest.principalId(), exactChild)
                            .filter(value -> childRequest.requestedArtifactVersion().filter(value.version()::equals).isPresent())
                            .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                    MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "MULTIMODAL_CHILD_SOURCE"))
                    : childRequest.requestedArtifactVersion()
                            .flatMap(version -> artifact(childRequest.tenantId(), childRequest.principalId(),
                                    childRequest.artifactId(), version))
                            .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                                    MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE, "MULTIMODAL_CHILD_SOURCE"));
            String parentWorkspaceId = parentWorkspaceId();
            if (parentWorkspaceId == null) {
                // Preserve existing local development compositions whose parent has no workspace attribution.
                return submit(childRequest, authenticated, null, null, exactChild, declaredChild.providerVersion());
            }
            String childWorkspaceId = artifactWorkspaceId(childSource.tenantId(), childSource.principalId(),
                            childSource.artifactId(), childSource.versionId())
                    .filter(value -> !value.isBlank())
                    .orElseThrow(() -> childWorkspaceNotAdmitted(
                            "declared child source has no persisted workspace attribution"));
            if (!parentWorkspaceId.equals(childWorkspaceId)) {
                throw childWorkspaceNotAdmitted(
                        "declared child source workspace does not match the persisted parent workspace");
            }
            return submit(childRequest, authenticated, parentWorkspaceId, null, exactChild, declaredChild.providerVersion());
        }

        private String parentWorkspaceId() {
            ProcessingJob storedParent = jobStore.findByRequest(parent.tenantId(), parent.requestId())
                    .filter(job -> job.principalId().equals(parent.principalId())
                            && job.jobType() == JobType.MULTIMODAL
                            && job.artifactId().equals(parent.artifactId()))
                    .orElseThrow(() -> new MediaCapabilityNotAdmittedException(
                            MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL_PARENT"));
            return jobStore.lifecycleWorkspaceId(storedParent.tenantId(), storedParent.jobId()).orElse(null);
        }

        private MediaCapabilityNotAdmittedException childWorkspaceNotAdmitted(String detail) {
            return new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "MULTIMODAL_CHILD_WORKSPACE", detail);
        }

        @Override
        public Optional<ProcessingJob> findJob(String jobId) {
            ensureOpen();
            return job(parent.tenantId(), parent.principalId(), jobId);
        }

        @Override
        public Optional<ProcessingJob> findJobByRequest(String requestId) {
            ensureOpen();
            // This lookup is used after a possibly lost submission acknowledgement.
            // A deterministic request id alone cannot distinguish a prior, conflicting
            // submission with the same visible source. Reconstruct the exact declared
            // request and compare its complete durable fingerprint before permitting
            // the caller to cancel the observed job.
            var spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(parent);
            if (spec == null) return Optional.empty();
            for (var child : spec.children()) {
                String expectedId = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                        .childRequestId(parent.requestId(), child.childKey());
                if (!expectedId.equals(requestId)) continue;
                String base = parent.correlationId().isBlank() ? "mm" : parent.correlationId();
                String correlation = base + ":" + child.childKey();
                if (correlation.length() > 512) correlation = correlation.substring(0, 512);
                var expected = new ProcessingJobRequest(expectedId, parent.tenantId(), parent.principalId(),
                        correlation, child.artifactId(), child.artifactVersion(), child.jobType(), child.providerHint(),
                        child.parameters(), parent.governanceContext());
                var selected = requireChildProviderVersion(selectProcessingProviders(expected),
                        child.providerVersion(), child.jobType());
                var provider = selected.getFirst();
                // This mirrors the provider-list binding in submit(). STT and
                // governed vision admit only the selected provider.
                if (child.jobType() == JobType.SPEECH_TO_TEXT || config.productionLike()
                        || sourceAuthorizationAuthority != null
                        || provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                    selected = List.of(provider);
                }
                var descriptors = selected.stream().map(candidate -> new ProviderDescriptor(candidate.providerId(),
                        candidate.providerVersion(), candidate.modelVersion(child.jobType()))).toList();
                return jobStore.findByRequest(parent.tenantId(), requestId)
                        .filter(job -> matchesExactMultimodalChildSubmission(expected, descriptors, job));
            }
            return Optional.empty();
        }

        @Override
        public CancellationOutcome cancelChild(String jobId) {
            ensureOpen();
            try {
                return cleanupOutcome(cancelOwnedJob(parent.tenantId(), parent.principalId(), jobId));
            } catch (IllegalArgumentException missingOrForeign) {
                return CancellationOutcome.UNSUPPORTED;
            }
        }

        @Override
        public CancellationOutcome cancelChild(ChildCleanupContext cleanup) {
            ensureOpen();
            if (!parent.requestId().equals(cleanup.parentRequestId())
                    || !java.util.Objects.equals(parentAttempt, cleanup.parentAttempt())) {
                return CancellationOutcome.UNSUPPORTED;
            }
            ProcessingJob storedParent = jobStore.findByRequest(parent.tenantId(), parent.requestId())
                    .filter(job -> job.principalId().equals(authenticated.principalId())).orElse(null);
            if (storedParent == null || (parentAttempt != null && !parentAttempt.jobId().equals(storedParent.jobId()))) {
                return CancellationOutcome.UNSUPPORTED;
            }

            var spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(parent);
            if (!matchesMultimodalParentSourceBinding(storedParent, spec)) return CancellationOutcome.UNSUPPORTED;
            ProcessingJob child = jobStore.find(parent.tenantId(), cleanup.childJobId()).orElse(null);
            if (!matchesMultimodalCleanupTarget(storedParent, spec, cleanup, child)) {
                return CancellationOutcome.UNSUPPORTED;
            }
            if (child.status() == JobStatus.ACCEPTED && cleanup.parentAttempt() != null) {
                if (jobStore.cancelUnclaimedMultimodalChild(child, cleanup).isPresent()) {
                    return CancellationOutcome.CONFIRMED;
                }
                child = jobStore.find(parent.tenantId(), cleanup.childJobId()).orElse(null);
                if (!matchesMultimodalCleanupTarget(storedParent, spec, cleanup, child)) {
                    return CancellationOutcome.UNSUPPORTED;
                }
            }
            return cleanupOutcome(cancelOwnedJob(child));
        }

        private CancellationOutcome cleanupOutcome(ProcessingJob stored) {
            if (stored.status() == JobStatus.CANCELLED) return CancellationOutcome.CONFIRMED;
            return terminal(stored.status()) ? CancellationOutcome.UNSUPPORTED : CancellationOutcome.REQUESTED_UNCONFIRMED;
        }

        @Override
        public CancellationOutcome cancelChild(String jobId, ParentCancellationContext parentRequest) {
            ensureOpen();
            if (parentRequest == null || !parentRequest.tenantId().equals(parent.tenantId())
                    || !parentRequest.parentJobId().equals(
                            jobStore.findByRequest(parent.tenantId(), parent.requestId())
                                    .map(ProcessingJob::jobId).orElse(""))) {
                return CancellationOutcome.UNSUPPORTED;
            }
            try {
                ProcessingJob parentJob = jobStore.find(parentRequest.tenantId(), parentRequest.parentJobId())
                        .filter(value -> value.principalId().equals(parent.principalId()))
                        .orElse(null);
                if (parentJob == null) return CancellationOutcome.UNSUPPORTED;
                var snapshot = jobStore.findMultimodalOperationSnapshot(parentJob.tenantId(), parentJob.jobId())
                        .orElse(null);
                if (snapshot == null) return CancellationOutcome.UNSUPPORTED;
                return cancelDeclaredChildFromParent(parentJob, snapshot.operationSpec(), jobId, parentRequest);
            } catch (IllegalArgumentException missingOrForeign) {
                return CancellationOutcome.UNSUPPORTED;
            }
        }

        @Override
        public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot>
                operationSnapshot(String jobId) {
            ensureOpen();
            return jobStore.findMultimodalOperationSnapshot(parent.tenantId(), jobId);
        }
    }

    private CancellationOutcome cancelDeclaredChildFromParent(
            ProcessingJob parentJob,
            com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec,
            String childJobId,
            ParentCancellationContext parentCause) {
        ParentCancellationContext persistedCause = persistedParentCancellationContext(parentJob);
        if (!parentCause.equals(persistedCause)
                || !matchesMultimodalParentSourceBinding(parentJob, spec)) return CancellationOutcome.UNSUPPORTED;
        ProcessingJob child = jobStore.find(parentJob.tenantId(), childJobId)
                .filter(value -> value.principalId().equals(parentJob.principalId()))
                .orElse(null);
        if (child == null || terminal(child.status())) return CancellationOutcome.UNSUPPORTED;

        boolean declared = spec.children().stream().anyMatch(candidate -> {
            String requestId;
            try {
                requestId = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                        .childRequestId(parentJob.requestId(), candidate.childKey());
            } catch (IllegalArgumentException invalid) {
                return false;
            }
            return matchesMultimodalChildBinding(parentJob, requestId, candidate, child);
        });
        if (!declared) return CancellationOutcome.UNSUPPORTED;

        String childRequestId = childCancellationRequestId(parentJob.tenantId(), parentJob.jobId(),
                parentCause.cancellationRequestId(), child.jobId());
        Map<String, Object> previous = canonicalCancellationRequest(child.result());
        long expectedVersion = previous != null && childRequestId.equals(previous.get("requestId"))
                && previous.get("expectedJobVersion") instanceof Number version
                ? version.longValue() : child.version();
        requestJobCancellation(child.tenantId(), child.principalId(), child.jobId(), childRequestId,
                expectedVersion, parentCause.reason(), parentCause);
        ProcessingJob stored = jobStore.find(child.tenantId(), child.jobId()).orElse(child);
        if (stored.status() == JobStatus.CANCELLED) return CancellationOutcome.CONFIRMED;
        return terminal(stored.status())
                ? CancellationOutcome.UNSUPPORTED
                : CancellationOutcome.REQUESTED_UNCONFIRMED;
    }

    static boolean matchesExactMultimodalChildSubmission(ProcessingJobRequest request,
            List<ProviderDescriptor> providers, ProcessingJob job) {
        return request != null && job != null && providers != null && !providers.isEmpty()
                && request.requestId().equals(job.requestId())
                && request.tenantId().equals(job.tenantId())
                && request.principalId().equals(job.principalId())
                && request.artifactId().equals(job.artifactId())
                && request.expectedArtifactVersion().equals(job.expectedArtifactVersion())
                && request.jobType() == job.jobType()
                && providers.getFirst().providerId().equals(job.providerId())
                && MediaJobRequestFingerprint.compute(request, providers).equals(job.requestFingerprint());
    }

    /**
     * Allows the dispatcher to create only the exact child requests persisted on its parent.
     * This protects the canonical submission path even if a configured multimodal provider
     * attempts to dispatch a different artifact, capability, version, or parameter set.
     */
    static boolean matchesDeclaredMultimodalChildRequest(
            ProcessingJobRequest parent, ProcessingJobRequest childRequest) {
        if (parent == null || childRequest == null
                || parent.jobType() != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL) {
            return false;
        }
        final com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec;
        try {
            spec = com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.from(parent);
        } catch (RuntimeException malformed) {
            return false;
        }
        if (spec == null) return false;
        for (var declared : spec.children()) {
            String expectedRequestId;
            try {
                expectedRequestId = com.ghatana.media.runtime.MediaRuntimeContracts
                        .MultimodalOperationSpec.childRequestId(parent.requestId(), declared.childKey());
            } catch (IllegalArgumentException malformedIdentity) {
                return false;
            }
            String parentCorrelation = parent.correlationId();
            String combinedCorrelation = (parentCorrelation == null || parentCorrelation.isBlank()
                    ? "mm" : parentCorrelation) + ":" + declared.childKey();
            String expectedCorrelation = combinedCorrelation.length() > 512
                    ? combinedCorrelation.substring(0, 512) : combinedCorrelation;
            if (childRequest.requestId().equals(expectedRequestId)
                    && childRequest.tenantId().equals(parent.tenantId())
                    && childRequest.principalId().equals(parent.principalId())
                    && childRequest.correlationId().equals(expectedCorrelation)
                    && childRequest.artifactId().equals(declared.artifactId())
                    && childRequest.requestedArtifactVersion()
                            .map(com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion::value)
                            .orElse("")
                            .equals(declared.artifactVersion())
                    && childRequest.jobType() == declared.jobType()
                    && childRequest.providerHint().equals(declared.providerHint())
                    && childRequest.parameters().equals(declared.parameters())
                    && childRequest.governanceContext().equals(parent.governanceContext())) {
                return true;
            }
        }
        return false;
    }

    private CompletableFuture<ProcessingOutcome> fallbackOrFail(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            List<MediaProcessingProvider> providers,
            int index,
            ProcessingAttempt attempt,
            Cancellation cancellation,
            java.util.concurrent.atomic.AtomicReference<CompletableFuture<Map<String, Object>>> active,
            MediaProcessingProvider failedProvider,
            Throwable failure,
            Instant jobDeadline,
            ProcessingContext.MonotonicDeadline jobBudget,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (attempt == null
                && !(unwrap(failure) instanceof ProviderHandoffFailure)
                && !(unwrap(failure) instanceof PreDispatchNoEffectException)
                && !(unwrap(failure) instanceof TimeoutException)
                && !cancellation.cancelled()
                && failedProvider.fallbackEligible(failure)
                && index + 1 < providers.size()) {
            workflowMetrics.record(MediaWorkflowMetrics.Event.RETRY);
            MediaProcessingProvider fallback = providers.get(index + 1);
            audit.warn("MEDIA_PROVIDER_FALLBACK tenantId={} requestId={} failedProvider={} fallbackProvider={} failureType={}",
                    request.tenantId(), request.requestId(), failedProvider.providerId(),
                    fallback.providerId(), failure.getClass().getSimpleName());
            return dispatchProcessing(
                    request, artifact, providers, index + 1, null, cancellation, active,
                    jobDeadline, jobBudget, sourceAuthorization, authenticated);
        }
        return CompletableFuture.failedFuture(failure);
    }

    void reconcileExpiredAttempts() {
        reconcileRecoverableJobs(false);
    }

    private void reconcileRecoverableJobs(boolean startup) {
        // recoverable() is deliberately bounded. Walk successive bounded batches while keeping
        // per-invocation progress so a poison row cannot starve later jobs. OUTCOME_UNKNOWN is
        // terminal for dispatch but remains an honest, non-retryable statement about finality.
        RecoveryCursor cursor = null;
        final int batchSize = 1_000;
        final int maximumJobsPerPass = 64_000;
        int processed = 0;
        while (processed < maximumJobsPerPass) {
            List<ProcessingJob> batch = jobStore.recoverableAfter(batchSize, cursor);
            if (batch.isEmpty()) return;
            cursor = RecoveryCursor.after(batch.getLast());
            for (ProcessingJob job : batch) {
                processed++;
                // The live submitter may still be between the ACCEPTED commit and its first claim.
                if (!startup && job.status() == JobStatus.ACCEPTED) continue;
                try {
                    Map<String, Object> cancellationRequest = canonicalCancellationRequest(job.result());
                    boolean cancelledBeforeDispatch = job.status() == JobStatus.ACCEPTED
                            && cancellationRequest != null
                            && "NO_DISPATCH".equals(cancellationRequest.get("providerOutcome"));
                    if (job.status() == JobStatus.ACCEPTED
                            && job.jobType() == JobType.RENDER
                            && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                            && preserveAcceptedCanonicalRenderForAuthenticatedReplay(job)) {
                        continue;
                    }
                    if (job.status() == JobStatus.ACCEPTED && !cancelledBeforeDispatch
                            && preserveAcceptedCanonicalTranscodeForDelegationReplay(job)) {
                        continue;
                    }
                    // A multimodal parent mid-dispatch at crash time may be fully
                    // reconstructible: its outcome is a pure function of the persisted
                    // operation spec and the durable child terminal states.
                    if (job.status() == JobStatus.RUNNING
                            && job.jobType()
                                    == com.ghatana.media.runtime.MediaRuntimeContracts
                                            .JobType.MULTIMODAL
                            && reconcileMultimodalParent(job)) {
                        continue;
                    }
                    if (job.status() == JobStatus.RUNNING && job.jobType() == JobType.TRANSCODE
                            && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                            && classifyExpiredUnmarkedCanonicalTranscodeNoEffect(job)) continue;
                    if (job.status() == JobStatus.RUNNING
                            && job.jobType() == JobType.RENDER
                            && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                            && classifyExpiredUnmarkedCanonicalRenderNoEffect(job)) {
                        continue;
                    }
                    if (job.status() == JobStatus.RUNNING && resolveExpiredAttemptFromProvider(job)) {
                        continue;
                    }
                    if (job.status() == JobStatus.RUNNING && job.jobType()
                            == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT) {
                        reconcileSpeechAttemptReadOnly(job);
                        ProcessingJob readBack = jobStore.find(job.tenantId(), job.jobId()).orElse(job);
                        if (readBack.status() != JobStatus.RUNNING) continue;
                    }
                    JobStatus recoveredStatus = cancelledBeforeDispatch ? JobStatus.CANCELLED
                            : job.status() == JobStatus.ACCEPTED ? JobStatus.FAILED : JobStatus.OUTCOME_UNKNOWN;
                    ProcessingJob reconciled = cancelledBeforeDispatch
                            ? confirmedCancellation(job, "NO_DISPATCH_PROVEN")
                            : transition(
                                    job, recoveredStatus,
                                    Map.of("reconciliation", job.status() == JobStatus.ACCEPTED
                                            ? "job had no durable dispatch attempt"
                                            : "provider outcome unknown after runtime restart",
                                            "providerOutcome", job.status() == JobStatus.ACCEPTED
                                            ? "NO_EFFECT_PROVEN" : "UNKNOWN"),
                                    job.status() == JobStatus.ACCEPTED
                                            ? "RESTART_NOT_DISPATCHED" : "PROCESSING_OUTCOME_UNKNOWN");
                    jobStore.reconcileExpired(job, reconciled, lifecycleEvent(job, reconciled, "INTERNAL"));
                    if (reconciled.status() == JobStatus.OUTCOME_UNKNOWN) {
                        workflowMetrics.record(MediaWorkflowMetrics.Event.UNKNOWN);
                    }
                    audit.warn("MEDIA_JOB_RECONCILED_AFTER_RESTART tenantId={} jobId={} priorStatus={}",
                            job.tenantId(), job.jobId(), job.status());
                } catch (RuntimeException failure) {
                    // Keep the row eligible for a later process pass, but do not block unrelated
                    // jobs in this bounded pass.
                    audit.error("MEDIA_JOB_RECONCILIATION_FAILED tenantId={} jobId={} failureType={}",
                            job.tenantId(), job.jobId(), failure.getClass().getSimpleName());
                }
            }
        }
        audit.warn("MEDIA_JOB_RECONCILIATION_PASS_LIMIT reached={}", maximumJobsPerPass);
    }

    /**
     * A canonical PXD-291 job accepted before its required Shared reference was durably recorded is not dispatchable
     * after restart. Keep that exact accepted request replayable so authenticated resubmission can recreate and
     * persist current delegation before any provider attempt starts.
     */
    private boolean preserveAcceptedCanonicalTranscodeForDelegationReplay(ProcessingJob job) {
        if (!startupCanonicalTranscodeDelegationRequired(job)) return false;
        try {
            if (jobStore.workloadDelegationReference(job.tenantId(), job.jobId(), 1).isPresent()) return false;
            audit.info("MEDIA_CANONICAL_TRANSCODE_AWAITING_DELEGATION_REPLAY_AFTER_RESTART tenantId={} jobId={}",
                    job.tenantId(), job.jobId());
            return true;
        } catch (RuntimeException unavailable) {
            // An unavailable reference read cannot prove a safe dispatch binding. Preserve the accepted request
            // for authenticated replay; the replay path must read/write the durable reference before dispatch.
            audit.warn("MEDIA_CANONICAL_TRANSCODE_DELEGATION_REFERENCE_UNAVAILABLE_AFTER_RESTART tenantId={} jobId={} failureType={}",
                    job.tenantId(), job.jobId(), unavailable.getClass().getSimpleName());
            return true;
        }
    }

    private boolean startupCanonicalTranscodeDelegationRequired(ProcessingJob job) {
        return workloadDelegation != null && job != null
                && job.jobType() == JobType.TRANSCODE
                && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                && Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(job.canonicalTargetOperationVersion());
    }

    private boolean classifyExpiredUnmarkedCanonicalTranscodeNoEffect(ProcessingJob running) {
        try {
            ProcessingAttempt attempt = jobStore.findProcessingAttempt(running.tenantId(), running.jobId(), 1)
                    .orElse(null);
            if (attempt == null || attempt.finality() != AttemptFinality.UNKNOWN
                    || !attempt.providerOperationId().isBlank() || !attempt.providerReceiptId().isBlank()) return false;
            ProcessingJob terminal = canonicalCancellationRequest(running.result()) != null
                    ? confirmedCancellation(running, "NO_DISPATCH_PROVEN")
                    : transition(running, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                            "TRANSCODE_NOT_DISPATCHED");
            return jobStore.classifyExpiredUnmarkedTranscodeNoEffect(
                    running, attempt, terminal, lifecycleEvent(running, terminal, "INTERNAL")).isPresent();
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_TRANSCODE_NO_EFFECT_CLASSIFICATION_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    running.tenantId(), running.jobId(), unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Resolves the pre-dispatch gap for an expired canonical local render. The store must prove the
     * dispatch marker and every exact output receipt are absent before classifying no effect.
     */
    private boolean classifyExpiredUnmarkedCanonicalRenderNoEffect(ProcessingJob running) {
        if (!RenderSubmissionSnapshot.OPERATION_REF.equals(running.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(running.canonicalTargetOperationVersion())) {
            return false;
        }
        final ProcessingAttempt staleAttempt;
        try {
            staleAttempt = jobStore.findProcessingAttempt(running.tenantId(), running.jobId(), 1).orElse(null);
        } catch (RuntimeException unavailable) {
            audit.warn("MEDIA_CANONICAL_RENDER_NO_EFFECT_CLASSIFICATION_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    running.tenantId(), running.jobId(), unavailable.getClass().getSimpleName());
            return false;
        }
        if (staleAttempt == null || staleAttempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                || staleAttempt.finality() != AttemptFinality.UNKNOWN
                || !staleAttempt.tenantId().equals(running.tenantId())
                || !staleAttempt.jobId().equals(running.jobId())
                || !staleAttempt.requestId().equals(running.requestId())
                || !staleAttempt.requestFingerprint().equals(running.requestFingerprint())) {
            return false;
        }

        Instant classifiedAt = clock.instant();
        ProcessingJob failed = new ProcessingJob(
                running.jobId(), running.requestId(), running.tenantId(), running.principalId(), "",
                JobType.RENDER, "", JobStatus.FAILED, running.createdAt(), running.startedAt(), classifiedAt,
                Map.of(), "RENDER_NO_EFFECT_PROVEN", running.version() + 1, "", running.requestFingerprint(),
                running.canonicalTargetOperationRef(), running.canonicalTargetOperationVersion());
        try {
            Optional<ProcessingJob> classified = jobStore.classifyExpiredUnmarkedRenderNoEffect(
                    running, staleAttempt, failed, lifecycleEvent(running, failed, "INTERNAL"));
            if (classified.isEmpty()) return false;
            ProcessingJob result = classified.orElseThrow();
            if (!result.jobId().equals(running.jobId()) || !result.requestId().equals(running.requestId())
                    || !result.requestFingerprint().equals(running.requestFingerprint())
                    || result.status() != JobStatus.FAILED
                    || !"RENDER_NO_EFFECT_PROVEN".equals(result.failureCode())) {
                audit.error("MEDIA_CANONICAL_RENDER_NO_EFFECT_CLASSIFICATION_INVALID tenantId={} jobId={}",
                        running.tenantId(), running.jobId());
                return false;
            }
            audit.warn("MEDIA_CANONICAL_RENDER_NO_EFFECT_PROVEN_AFTER_RESTART tenantId={} jobId={} attemptNumber={} fencingToken={}",
                    running.tenantId(), running.jobId(), staleAttempt.attemptNumber(), staleAttempt.fencingToken());
            return true;
        } catch (RuntimeException unavailable) {
            // A missing classifier, failed receipt query, or uncertain transaction retains the existing UNKNOWN path.
            audit.warn("MEDIA_CANONICAL_RENDER_NO_EFFECT_CLASSIFICATION_UNAVAILABLE tenantId={} jobId={} failureType={}",
                    running.tenantId(), running.jobId(), unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * A durable accepted recorder render may have crashed after admission and before its first fenced attempt.
     * Startup lacks an authenticated principal and the compose-time render owners, so it preserves only a complete,
     * untouched canonical snapshot for an exact authenticated submit replay to resume later.
     */
    private boolean preserveAcceptedCanonicalRenderForAuthenticatedReplay(ProcessingJob job) {
        try {
            if (jobStore.findProcessingAttempt(job.tenantId(), job.jobId(), 1).isPresent()) return false;
            RenderSubmissionSnapshot snapshot = jobStore.findRenderSubmissionSnapshot(
                    job.tenantId(), job.jobId()).orElse(null);
            if (snapshot == null) return false;
            Map<String, Object> authority = snapshot.resolvedPurposeAndRightsDecisionRefs();
            Object rawBounds = authority.get("renderExecutionBounds");
            acceptedRenderProviderVersion(snapshot);
            Object rawRights = authority.get("sourceRightsDecisionRefs");
            return snapshot.requestId().equals(job.requestId())
                    && snapshot.requestFingerprint().equals(job.requestFingerprint())
                    && RenderSubmissionSnapshot.OPERATION_REF.equals(snapshot.targetOperationRef())
                    && snapshot.targetOperationVersion() == 1L
                    && job.tenantId().equals(snapshot.resolvedPlan().tenantId())
                    && job.canonicalTargetOperationVersion() != null
                    && job.canonicalTargetOperationVersion() == 1L
                    && rawBounds instanceof Map<?, ?> bounds
                    && bounds.keySet().containsAll(Set.of(
                            "maximumDurationMs", "maximumInputBytes", "maximumOutputBytes",
                            "maximumAttempts", "maximumCostUnits", "effectiveMaximumInputBytes",
                            "effectiveMaximumOutputBytes", "effectiveMaximumDurationFrames",
                            "effectiveMaximumSourceBytes", "effectiveMaximumClips"))
                    && rawRights instanceof List<?> rights
                    && rights.size() == snapshot.sourceSnapshot().artifactVersionRefs().size();
        } catch (RuntimeException unreadable) {
            // Unverifiable accepted work is not preserved as a resumable render.
            return false;
        }
    }

    /**
     * Finalizes one RUNNING job whose owner lease expired from the provider's own read-only, exact statement about
     * its effect, only for a provider that declares {@code reconcilesExpiredAttempts()}. A verified SUCCEEDED
     * receipt completes supported jobs without re-running anything; TRANSCODE success remains unresolved because
     * startup has no ingress-minted source authority. A provider-proven NO_EFFECT_PROVEN or FAILED attempt fails it;
     * anything else (no durable attempt, unmatched receipt, UNKNOWN, a read that errors or is slow) returns false
     * so the caller records the honest OUTCOME_UNKNOWN. No source content or authority is reconstructed at startup.
     */
    boolean resolveExpiredAttemptFromProvider(ProcessingJob job) {
        try {
            ProcessingAttempt attempt = jobStore.findProcessingAttempt(job.tenantId(), job.jobId(), 1).orElse(null);
            if (attempt == null || !attempt.tenantId().equals(job.tenantId())
                    || !attempt.jobId().equals(job.jobId()) || !attempt.requestId().equals(job.requestId())
                    || attempt.providerOperationId().isBlank() || attempt.providerReceiptId().isBlank()) return false;
            if (workloadDelegation != null && !workloadDelegationCurrent(job, attempt)) return false;
            MediaProcessingProvider provider = processingProviders.stream()
                    .filter(candidate -> candidate.providerId().equals(attempt.providerId()))
                    .filter(candidate -> candidate.capabilities().contains(job.jobType()))
                    .filter(MediaProcessingProvider::reconcilesExpiredAttempts)
                    .findFirst().orElse(null);
            if (provider == null) return false;
            CompletableFuture<ProviderAttemptObservation> read = provider.reconcileAttempt(attempt.query());
            ProviderAttemptObservation observation;
            try {
                observation = read.get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                read.cancel(true);
                return false;
            }
            if (observation == null || !observation.query().equals(attempt.query())
                    || !observation.providerReceiptId().equals(attempt.providerReceiptId())) return false;
            if (observation.finality() == AttemptFinality.SUCCEEDED
                    && requiresCurrentSourceRightsForRecovery(job, provider)) {
                // Receipt reconciliation is not authorization to disclose source-derived output.
                // Startup has no ingress identity or current source-rights evidence, so these jobs
                // remain UNKNOWN until an authenticated path can revalidate the exact source use.
                audit.warn("MEDIA_JOB_SOURCE_RIGHTS_RECOVERY_AUTHORITY_UNAVAILABLE tenantId={} jobId={} jobType={}",
                        job.tenantId(), job.jobId(), job.jobType());
                return false;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            ProcessingJob terminal;
            switch (observation.finality()) {
                case SUCCEEDED -> {
                    result.putAll(observation.result());
                    result.put("modality", job.jobType().name());
                    result.put("providerId", provider.providerId());
                    result.put("providerVersion", provider.providerVersion());
                    result.put("modelVersion", provider.modelVersion(job.jobType()));
                    result.put("sourceArtifactRef", "urn:ghatana:media-artifact:" + job.artifactId());
                    result.put("providerOutcome", "SUCCEEDED");
                    result.put("reconciliation", "provider receipt verified after restart; the work was not re-run");
                    result.put("providerReceiptDigest", sha256Hex(attempt.providerReceiptId()));
                    terminal = transition(job, provider.providerId(), JobStatus.COMPLETED, Map.copyOf(result), "");
                }
                case NO_EFFECT_PROVEN, FAILED -> {
                    result.put("providerOutcome", observation.finality().name());
                    result.put("reconciliation", "provider proved no committed effect after restart");
                    terminal = observation.finality() == AttemptFinality.NO_EFFECT_PROVEN
                            && hasCanonicalCancellation(job)
                            ? confirmedCancellation(job, "NO_EFFECT_PROVEN")
                            : transition(job, JobStatus.FAILED, Map.copyOf(result),
                                    observation.finality() == AttemptFinality.NO_EFFECT_PROVEN
                                            ? "RESTART_NO_EFFECT_PROVEN" : "PROVIDER_FINAL_FAILURE");
                }
                default -> { return false; }
            }
            if (workloadDelegation != null && !workloadDelegationCurrent(job, attempt)) return false;
            jobStore.resolveExpiredAttempt(job, attempt, terminal, observation, lifecycleEvent(job, terminal, "INTERNAL"));
            audit.warn("MEDIA_JOB_RESOLVED_AFTER_RESTART tenantId={} jobId={} finality={} status={}",
                    job.tenantId(), job.jobId(), observation.finality(), terminal.status());
            return true;
        } catch (Exception unresolved) {
            // Keep the row eligible for the normal path, which records OUTCOME_UNKNOWN.
            return false;
        }
    }

    private boolean requiresCurrentSourceRightsForRecovery(
            ProcessingJob job, MediaProcessingProvider provider) {
        return job.jobType() == JobType.TRANSCODE
                || WAVE2_SOURCE_RIGHTS_JOB_TYPES.contains(job.jobType())
                || provider.processingBoundary() == ProcessingBoundary.EXTERNAL
                || config.productionLike() && PRODUCTION_SOURCE_RIGHTS_JOB_TYPES.contains(job.jobType());
    }

    /** Performs a bounded exact provider status read for STT without replaying work. */
    private void reconcileSpeechAttemptReadOnly(ProcessingJob job) {
        try {
            // The runtime currently admits one provider attempt per job. A missing durable
            // attempt or receipt leaves the existing UNKNOWN recovery result untouched.
            ProcessingAttempt attempt = jobStore.findProcessingAttempt(job.tenantId(), job.jobId(), 1)
                    .orElse(null);
            if (attempt == null || !attempt.tenantId().equals(job.tenantId())
                    || !attempt.jobId().equals(job.jobId())
                    || !attempt.requestId().equals(job.requestId())
                    || attempt.providerOperationId().isBlank() || attempt.providerReceiptId().isBlank()) return;
            MediaProcessingProvider provider = processingProviders.stream()
                    .filter(candidate -> candidate.providerId().equals(attempt.providerId()))
                    .filter(candidate -> candidate.capabilities().contains(
                            com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT))
                    .findFirst().orElse(null);
            if (provider == null) return;
            CompletableFuture<ProviderAttemptObservation> read = provider.reconcileAttempt(attempt.query());
            ProviderAttemptObservation observation;
            try {
                observation = read.get(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                read.cancel(true);
                return;
            }
            if (observation == null || !observation.query().equals(attempt.query())
                    || !observation.providerReceiptId().equals(attempt.providerReceiptId())) return;
            // Startup cannot reconstruct an authenticated principal or current source-rights
            // evidence from persisted identifiers. Preserve only a safe disposition summary.
            if (observation.finality() == AttemptFinality.SUCCEEDED) {
                String receiptDigest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(attempt.providerReceiptId().getBytes(StandardCharsets.UTF_8)));
                ProcessingJob current = jobStore.find(job.tenantId(), job.jobId()).orElse(job);
                ProcessingJob updated = transition(current, JobStatus.OUTCOME_UNKNOWN, Map.of(
                        "reconciliation", "provider succeeded; current source authorization unavailable",
                        "providerStatus", "SUCCEEDED",
                        "providerReceiptDigest", receiptDigest), "PROCESSING_OUTCOME_UNKNOWN");
                jobStore.reconcileExpired(current, updated, lifecycleEvent(current, updated, "INTERNAL"));
            }
        } catch (Exception ignored) {
            // A malformed, absent, unknown, failed, or slow status query cannot prove a
            // user-visible outcome. The normal recovery path persists OUTCOME_UNKNOWN.
        }
    }

    /**
     * Reconstructs one crashed multimodal parent from its durable operation spec and the
     * independently durable child terminal states. Returns true only when an exact
     * terminal outcome is derivable; ambiguous states keep the default OUTCOME_UNKNOWN
     * path — reconciliation never fabricates a result and never redispatches a child.
     */
    private boolean reconcileMultimodalParent(ProcessingJob job) {
        try {
            var snapshot = jobStore.findMultimodalOperationSnapshot(job.tenantId(), job.jobId());
            if (snapshot.isEmpty()) return false;
            var spec = snapshot.orElseThrow().operationSpec();
            if (!matchesMultimodalParentSourceBinding(job, spec)) return false;
            List<ProcessingJob> children = new java.util.ArrayList<>();
            for (var child : spec.children()) {
                String childRequestId = com.ghatana.media.runtime.MediaRuntimeContracts
                        .MultimodalOperationSpec.childRequestId(job.requestId(), child.childKey());
                var found = jobStore.findByRequest(job.tenantId(), childRequestId)
                        .filter(found2 -> matchesMultimodalChildBinding(
                                job, childRequestId, child, found2));
                if (found.isEmpty()) return false;
                children.add(found.orElseThrow());
            }
            ParentCancellationContext parentCancellation = persistedParentCancellationContext(job);
            if (parentCancellation != null) {
                for (int index = 0; index < children.size(); index++) {
                    ProcessingJob child = children.get(index);
                    if (terminal(child.status())) continue;
                    cancelDeclaredChildFromParent(job, spec, child.jobId(), parentCancellation);
                    children.set(index, jobStore.find(child.tenantId(), child.jobId()).orElse(child));
                }
            }
            boolean allCompleted = children.stream()
                    .allMatch(child -> child.status() == JobStatus.COMPLETED);
            boolean anyCancelled = children.stream()
                    .anyMatch(child -> child.status() == JobStatus.CANCELLED);
            boolean allTerminal = children.stream().allMatch(child -> switch (child.status()) {
                case COMPLETED, FAILED, CANCELLED, OUTCOME_UNKNOWN -> true;
                default -> false;
            });
            // A RUNNING child row alone does not prove a live lease owner or a safe resume
            // path after restart. Leave the parent for generic OUTCOME_UNKNOWN recovery;
            // an all-completed child set also needs current authority before disclosure.
            if (!allTerminal) return false;
            // A child cancellation is not proof that its dispatched provider had no
            // effect. Restart cannot safely turn a failed sibling plus a cancelled
            // child into parent NO_EFFECT_PROVEN; preserve the generic UNKNOWN result.
            if (anyCancelled) {
                if (children.size() != 1 || !com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                        .LOCAL_DELEGATING_PROVIDER_ID.equals(job.providerId())
                        || !com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                                .SOURCE_GROUNDED_OPERATION_REF.equals(spec.operationRef())) return false;
                ProcessingJob child = children.getFirst();
                if (!child.result().containsKey(ChildCleanupContext.NO_DISPATCH_RESULT_KEY)) return false;
                ProcessingJob failed = transition(job, JobStatus.FAILED,
                        Map.of("childOutcome", "NO_DISPATCH", "providerOutcome", "NO_EFFECT_PROVEN"),
                        "MULTIMODAL_CHILD_FAILED");
                return jobStore.reconcileExpiredSingleChildNoDispatch(
                        job, failed, child, lifecycleEvent(job, failed, "INTERNAL"));
            }
            // A FAILED child row does not itself prove that its provider produced no
            // effect. This applies even when every child failed. Preserve UNKNOWN
            // unless a separate exact no-dispatch proof applies above.
            if (allCompleted) {
                // Startup has persisted identity strings and decision references, but no
                // fresh authenticated principal or full authorization Evidence. Rebuilding
                // either from those strings would turn identity into authentication and
                // old child success into current source authority. Keep parent finality
                // UNKNOWN until an owner-authorized recovery contract is available.
                audit.warn("MEDIA_MULTIMODAL_PARENT_CURRENT_AUTHORITY_UNAVAILABLE tenantId={} jobId={}",
                        job.tenantId(), job.jobId());
                return false;
            }
            return false;
        } catch (RuntimeException failure) {
            audit.error("MEDIA_MULTIMODAL_RECONCILE_FAILED tenantId={} jobId={} failureType={}",
                    job.tenantId(), job.jobId(), failure.getClass().getSimpleName());
            return false;
        }
    }

    /** The durable operation snapshot must still identify the exact target operation and source on its parent row. */
    static boolean matchesMultimodalParentSourceBinding(
            ProcessingJob parent,
            com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec) {
        return parent != null && spec != null
                && parent.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL
                && spec.operationRef().equals(parent.canonicalTargetOperationRef())
                && Long.valueOf(spec.operationVersion()).equals(parent.canonicalTargetOperationVersion())
                && parent.artifactId().equals(spec.sourceArtifactId())
                && parent.expectedArtifactVersion().equals(spec.sourceVersion());
    }

    static boolean matchesMultimodalCleanupTarget(ProcessingJob parent,
            com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec,
            ChildCleanupContext cleanup, ProcessingJob child) {
        if (child == null || !child.jobId().equals(cleanup.childJobId())
                || !child.requestFingerprint().equals(cleanup.childFingerprint())
                || !parent.requestId().equals(cleanup.parentRequestId())) return false;
        String triggerRequest = cleanup.triggerChildRequestId();
        String targetRequest = cleanup.childRequestId();
        if ((cleanup.trigger() == com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger.AMBIGUOUS_SUBMISSION
                && !triggerRequest.equals(targetRequest)) || (!triggerRequest.isEmpty()
                && spec.children().stream().noneMatch(declared -> triggerRequest.equals(
                        com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.childRequestId(
                                parent.requestId(), declared.childKey()))))) return false;
        return spec.children().stream().anyMatch(declared -> targetRequest.equals(
                com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.childRequestId(
                        parent.requestId(), declared.childKey()))
                && matchesMultimodalChildBinding(parent, targetRequest, declared, child));
    }

    /** A terminal child is usable only when its durable identity still matches the parent spec. */
    static boolean matchesMultimodalChildBinding(
            ProcessingJob parent,
            String expectedRequestId,
            com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ChildOperationSpec child,
            ProcessingJob actual) {
        return actual.requestId().equals(expectedRequestId)
                && actual.tenantId().equals(parent.tenantId())
                && actual.principalId().equals(parent.principalId())
                && actual.artifactId().equals(child.artifactId())
                && actual.expectedArtifactVersion().equals(child.artifactVersion())
                && actual.jobType() == child.jobType()
                && (child.providerHint().isBlank()
                        || actual.providerId().equals(child.providerHint()))
                && actual.requestFingerprint().matches("sha256:[0-9a-f]{64}");
    }

    static String acceptedEventClassification(String sourceClassification) {
        if (sourceClassification == null || sourceClassification.isBlank()) {
            throw new IllegalArgumentException("Source artifact classification is required for accepted events");
        }
        DataClassification source = DataClassification.valueOf(sourceClassification);
        return source.isAtLeast(DataClassification.INTERNAL) ? source.name() : DataClassification.INTERNAL.name();
    }

    static String attemptFingerprint(
            ProcessingJobRequest request, MediaArtifact artifact, MediaProcessingProvider provider) {
        MediaGovernanceContext g = request.governanceContext();
        Map<String, Object> identity = new java.util.TreeMap<>();
        identity.put("tenantId", request.tenantId());
        identity.put("requestId", request.requestId());
        identity.put("principalId", request.principalId());
        identity.put("artifactId", request.artifactId());
        identity.put("artifactVersion", artifact.version().value());
        identity.put("artifactVersionId", artifact.versionId());
        identity.put("artifactDigest", artifact.sha256());
        identity.put("jobType", request.jobType().name());
        identity.put("providerId", provider.providerId());
        identity.put("providerVersion", provider.providerVersion());
        identity.put("modelVersion", provider.modelVersion(request.jobType()));
        identity.put("providerHint", request.providerHint());
        if (request.canonicalTargetOperationRef() != null) {
            identity.put("targetOperationRef", request.canonicalTargetOperationRef());
            identity.put("targetOperationVersion", request.canonicalTargetOperationVersion());
        }
        identity.put("parameters", canonicalValue(request.parameters()));
        identity.put("governance", Map.ofEntries(
                Map.entry("consentId", g.consentId()), Map.entry("purpose", g.purpose()),
                Map.entry("classification", g.classification().name()), Map.entry("residency", g.residency()),
                Map.entry("allowedRegions", new java.util.TreeSet<>(g.allowedRegions())),
                Map.entry("externalProcessingAllowed", g.externalProcessingAllowed()),
                Map.entry("retentionPolicy", g.retentionPolicy()),
                Map.entry("providerRetentionAllowed", g.providerRetentionAllowed()),
                Map.entry("biometricProcessingAllowed", g.biometricProcessingAllowed()),
                Map.entry("biometricProcessingBasis", g.biometricProcessingBasis()),
                Map.entry("biometricSensitivity", g.biometricSensitivity().name()),
                Map.entry("automationRisk", g.automationRisk().name())));
        return hash(new tools.jackson.databind.ObjectMapper().writeValueAsString(identity));
    }

    private static Object canonicalValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), canonicalValue(nested)));
            return sorted;
        }
        if (value instanceof Iterable<?> values) {
            List<Object> canonical = new ArrayList<>();
            values.forEach(nested -> canonical.add(canonicalValue(nested)));
            return canonical;
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> canonical = new ArrayList<>();
            for (int i = 0; i < java.lang.reflect.Array.getLength(value); i++)
                canonical.add(canonicalValue(java.lang.reflect.Array.get(value, i)));
            return canonical;
        }
        return value;
    }

    private static boolean hasProviderReceipt(Map<String, Object> result) {
        return providerIdentifierOrEmpty(result, "providerOperationId").length() <= 512
                && providerIdentifierOrEmpty(result, "providerReceiptId").length() <= 512
                && !providerIdentifierOrEmpty(result, "providerOperationId").isBlank()
                && !providerIdentifierOrEmpty(result, "providerReceiptId").isBlank();
    }

    private static String providerIdentifier(Map<String, Object> result, String key) {
        String value = providerIdentifierOrEmpty(result, key);
        if (value.isBlank() || value.length() > 512) {
            throw new IllegalArgumentException("Provider response is missing a bounded receipt identity");
        }
        return value;
    }

    private static String providerIdentifierOrEmpty(Map<String, Object> result, String key) {
        Object value = result == null ? null : result.get(key);
        return value instanceof String text ? text.trim() : "";
    }

    private static MediaLifecycleEvent lifecycleEvent(
            ProcessingJob prior,
            ProcessingJob terminal,
            ProcessingJobRequest request,
            MediaArtifact artifact) {
        return lifecycleEvent(prior, terminal, artifact.classification(), request.correlationId());
    }

    private static MediaLifecycleEvent lifecycleEvent(
            ProcessingJob prior, ProcessingJob terminal, String classification) {
        return lifecycleEvent(prior, terminal, classification, prior.requestId());
    }

    private static MediaLifecycleEvent lifecycleEvent(
            ProcessingJob prior, ProcessingJob terminal, String classification, String correlationId) {
        String eventType = "media.job." + terminal.status().name().toLowerCase(java.util.Locale.ROOT);
        return new MediaLifecycleEvent(
                "media:" + eventType + ":" + terminal.jobId() + ":" + terminal.version(),
                eventType, terminal.tenantId(), terminal.principalId(), correlationId,
                terminal.requestId(), "job", terminal.jobId(), terminal.version(), classification,
                Instant.now(), Map.of("artifactId", terminal.artifactId(), "jobType", terminal.jobType().name(),
                        "providerId", terminal.providerId(), "status", terminal.status().name(),
                        "failureCode", terminal.failureCode(), "priorVersion", prior.version()));
    }

    private static MediaLifecycleEvent unknownOutcomeEvent(
            ProcessingJob unknown, String classification, String correlationId) {
        return new MediaLifecycleEvent(
                "media:MEDIA_JOB_OUTCOME_UNKNOWN:" + unknown.jobId() + ":" + unknown.version(),
                "MEDIA_JOB_OUTCOME_UNKNOWN", unknown.tenantId(), unknown.principalId(), correlationId,
                unknown.requestId(), "job", unknown.jobId(), unknown.version(), classification,
                Instant.now(), Map.of());
    }

    static void requireParentProviderVersion(
            com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec spec,
            MediaProcessingProvider provider) {
        var binding = spec.parentProvider();
        if (binding.isPresent() && (!binding.orElseThrow().id().equals(provider.providerId())
                || !binding.orElseThrow().version().equals(provider.providerVersion()))) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE, "MULTIMODAL",
                    "declared parent provider version is unavailable");
        }
    }

    /** A pinned child may not fall back to another version of the same provider. */
    static List<MediaProcessingProvider> requireChildProviderVersion(
            List<MediaProcessingProvider> selected, String requiredVersion, JobType jobType) {
        if (requiredVersion.isEmpty()) return selected;
        List<MediaProcessingProvider> exact = selected.stream()
                .filter(provider -> requiredVersion.equals(provider.providerVersion())).limit(1).toList();
        if (exact.isEmpty()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE,
                    jobType.name(), "declared child provider version is unavailable");
        }
        return exact;
    }

    private List<MediaProcessingProvider> selectProcessingProviders(ProcessingJobRequest request) {
        return selectProcessingProviders(request.jobType(), request.providerHint());
    }

    private List<MediaProcessingProvider> selectProcessingProviders(
            com.ghatana.media.runtime.MediaRuntimeContracts.JobType jobType, String providerHint) {
        String hint = providerHint == null ? "" : providerHint;
        List<MediaProcessingProvider> configured = processingProviders.stream()
                .filter(provider -> provider.capabilities() != null
                        && provider.capabilities().contains(jobType))
                .filter(provider -> hint.isBlank()
                        || provider.providerId().equalsIgnoreCase(hint))
                .toList();
        List<MediaProcessingProvider> eligible = processingProviders.stream()
                .filter(provider -> usableProcessingProvider(provider, config.productionLike())
                        && provider.capabilities().contains(jobType))
                .filter(provider -> hint.isBlank()
                        || provider.providerId().equalsIgnoreCase(hint))
                .sorted(Comparator.comparingInt(MediaProcessingProvider::priority)
                        .thenComparing(provider -> canonical(provider.providerId())))
                .toList();
        if (eligible.isEmpty()) {
            MediaCapabilityNotAdmittedException.Reason reason = configured.isEmpty()
                    ? MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED
                    : MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE;
            throw new MediaCapabilityNotAdmittedException(reason, jobType.name());
        }
        return eligible;
    }

    private MediaStreamingProvider selectStreamingProvider(StreamSessionRequest request) {
        return streamingProviders.stream()
                .filter(provider -> !(provider instanceof MediaDevWhisperStreamProvider))
                .filter(provider -> usableStreamingProvider(provider, config.productionLike())
                        && provider.capabilities().contains(request.streamKind()))
                .filter(provider -> request.providerHint().isBlank()
                        || provider.providerId().equalsIgnoreCase(request.providerHint()))
                .sorted(Comparator.comparingInt(MediaStreamingProvider::priority)
                        .thenComparing(provider -> canonical(provider.providerId())))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No Media streaming provider available for " + request.streamKind()));
    }

    private MediaStreamingProvider provider(
            String providerId,
            com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind kind) {
        return streamingProviders.stream()
                .filter(provider -> provider.providerId().equalsIgnoreCase(providerId)
                        && usableStreamingProvider(provider, config.productionLike())
                        && provider.capabilities().contains(kind))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Media streaming provider is unavailable: " + providerId));
    }

    private ConsentDecision consentFor(
            String tenantId,
            String principalId,
            MediaGovernanceContext governance,
            String operation,
            ProcessingBoundary boundary,
            String processingRegion,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention retention) {
        return consentFor(tenantId, principalId, governance, operation, boundary,
                processingRegion, retention, false);
    }

    private ConsentDecision consentFor(
            String tenantId,
            String principalId,
            MediaGovernanceContext governance,
            String operation,
            ProcessingBoundary boundary,
            String processingRegion,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention retention,
            boolean verifyLocalAuthority) {
        io.micrometer.core.instrument.Timer.Sample policySample = workflowMetrics.startTimer();
        try {
            // Preserve the local development path when no consent authority is configured, while
            // allowing stream callers to require a configured authority even for local execution.
            // Other local processing keeps its existing contract through the default overload.
            if (boundary == ProcessingBoundary.LOCAL
                    && (!verifyLocalAuthority || consentAuthority == null)) {
                return ConsentDecision.unverified();
            }
            if (consentAuthority == null || !consentAuthority.ready()) {
                throw denied("CONSENT_AUTHORITY_UNAVAILABLE",
                        "Media processing requires a ready consent authority");
            }
            ConsentDecision decision = java.util.Objects.requireNonNull(
                    consentAuthority.verify(tenantId, principalId, governance, operation),
                    "Media consent authority returned null decision");
            if (!decision.activeAt(clock.instant())) {
                throw denied("CONSENT_UNVERIFIED_OR_EXPIRED",
                        "Media consent is not active for external processing");
            }
            Instant now = clock.instant();
            if (decision.verifiedAt().isAfter(now.plusSeconds(1))
                    || decision.verifiedAt().plus(MAX_CONSENT_DECISION_AGE).isBefore(now)) {
                throw denied("CONSENT_STALE", "Media consent decision is stale for external processing");
            }
            if (!governance.consentId().equals(decision.consentId())) {
                throw denied("CONSENT_IDENTITY_MISMATCH",
                        "Media consent identity does not match requested consent");
            }
            if (verifyLocalAuthority && boundary == ProcessingBoundary.LOCAL
                    && !decision.permitsPurpose(governance.purpose())) {
                throw denied("PURPOSE_NOT_ALLOWED",
                        "Current consent does not permit the requested Media purpose");
            }
            return decision;
        } finally {
            workflowMetrics.stopTimer(policySample, MediaWorkflowMetrics.Stage.POLICY);
        }
    }

    /** Central effect-boundary authorization, independent of provider implementation behavior. */
    private static void requireExternalEffectAuthorization(
            MediaGovernanceContext governance,
            ConsentDecision consent,
            String processingRegion,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention retention,
            String artifactClassification,
            boolean biometricRequested) {
        if (!governance.externalProcessingAllowed() || !consent.externalProcessingAllowed()) {
            throw denied("EXTERNAL_PROCESSING_NOT_ALLOWED",
                    "External processing is not permitted by current consent");
        }
        if (!consent.permitsPurpose(governance.purpose())) {
            throw denied("PURPOSE_NOT_ALLOWED", "Current consent does not permit the requested purpose");
        }
        if (!governance.permitsRegion(processingRegion) || !consent.permitsRegion(processingRegion)) {
            throw denied("REGION_NOT_ALLOWED", "Current consent does not permit the selected processing region");
        }
        if (!governance.consentId().equals(consent.consentId())) {
            throw denied("CONSENT_IDENTITY_MISMATCH", "Current consent identity does not match the request");
        }
        if ((governance.biometricProcessingAllowed() && !consent.biometricProcessingAllowed())
                || (biometricRequested
                        && (!governance.biometricProcessingAllowed() || !consent.biometricProcessingAllowed()))) {
            throw denied("BIOMETRIC_NOT_ALLOWED", "Current consent does not permit biometric processing");
        }
        if (retention != null && retention != com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE
                && (!governance.providerRetentionAllowed() || !consent.permitsProviderRetention(retention))) {
            throw denied("PROVIDER_RETENTION_NOT_ALLOWED",
                    "Verified consent does not permit the provider retention posture");
        }
        if (artifactClassification != null) {
            final com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification artifactFloor;
            try {
                artifactFloor = com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.valueOf(
                        artifactClassification.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (RuntimeException invalidClassification) {
                throw denied("ARTIFACT_CLASSIFICATION_INVALID",
                        "Media artifact classification is not canonical", invalidClassification);
            }
            if (!governance.classification().isAtLeast(artifactFloor)) {
                throw denied("ARTIFACT_CLASSIFICATION_MISMATCH",
                        "Request classification cannot lower the artifact classification floor");
            }
        }
    }

    private static boolean requestsBiometricProcessing(Map<String, Object> parameters) {
        if (parameters == null) return false;
        for (String key : BIOMETRIC_PROCESSING_PARAMETER_KEYS) {
            Object value = parameters.get(key);
            if (Boolean.TRUE.equals(value)
                    || value instanceof String text && "true".equalsIgnoreCase(text.trim())) return true;
        }
        return false;
    }

    private static MediaAuthorizationDeniedException denied(String reasonCode, String message) {
        audit.warn("MEDIA_EFFECT_DENIED reason={}", reasonCode);
        return new MediaAuthorizationDeniedException(reasonCode, message, null);
    }

    private static MediaAuthorizationDeniedException denied(
            String reasonCode, String message, Throwable cause) {
        audit.warn("MEDIA_EFFECT_DENIED reason={}", reasonCode);
        return new MediaAuthorizationDeniedException(reasonCode, message, cause);
    }

    private StreamControl streamControlFor(StreamSession session) {
        MediaStreamingProvider provider = provider(session.providerId(), session.streamKind());
        MediaGovernanceContext governance = governanceFromSession(session);
        ConsentDecision consent = verifiedStreamConsent(
                session.tenantId(), session.principalId(), governance,
                "stream:" + session.streamKind().name(), provider);
        return new StreamControl(new Cancellation(), provider, governance, consent);
    }

    private ConsentDecision refreshConsent(StreamSession session, StreamControl control) {
        return verifiedStreamConsent(
                session.tenantId(), session.principalId(), control.governance(),
                "stream:" + session.streamKind().name(), control.provider());
    }

    /** Stream-path policy denials surface as typed zero-effect capability errors. */
    private ConsentDecision verifiedStreamConsent(
            String tenantId,
            String principalId,
            MediaGovernanceContext governance,
            String operation,
            MediaStreamingProvider provider) {
        try {
            ConsentDecision consent = consentFor(tenantId, principalId, governance, operation,
                    provider.processingBoundary(), provider.processingRegion(),
                    provider.providerDataRetention(), true);
            if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
                requireExternalEffectAuthorization(governance, consent, provider.processingRegion(),
                        provider.providerDataRetention(), null, governance.biometricProcessingAllowed());
            }
            return consent;
        } catch (MediaAuthorizationDeniedException denial) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED,
                    operation, denial.reasonCode() + ": " + denial.getMessage());
        }
    }

    private static void requireStreamSourceAdmission(MediaStreamingProvider provider) {
        if (provider.processingBoundary() == ProcessingBoundary.EXTERNAL) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "STREAM_SOURCE_RIGHTS",
                    "authoritative source rights and classification admission is unavailable");
        }
    }

    private static boolean isPreDispatchNoEffect(Throwable failure) {
        return failure instanceof MediaAuthorizationDeniedException
                || failure instanceof MediaCapabilityNotAdmittedException
                || failure instanceof PreDispatchDeadlineExceededException
                || failure instanceof CancellationException
                || failure instanceof WorkloadDelegationDeniedException
                || failure instanceof WorkloadDelegationConflictException;
    }

    static void requireProviderHandoffOpen(Cancellation cancellation, ProcessingContext.MonotonicDeadline budget,
                                           boolean runtimeClosed) {
        cancellation.throwIfCancelled();
        if (runtimeClosed) throw new CancellationException("Media runtime closed before provider handoff");
        if (budget.expired()) throw new PreDispatchDeadlineExceededException();
    }

    private static boolean isExplicitRenderCancellation(Throwable failure) {
        if (MediaDevCompositeRenderRuntime.hasUnconfirmedCancellationCleanup(failure)) return false;
        for (Throwable current = failure; current != null && current.getCause() != current;
             current = current.getCause()) {
            if (current instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                    && "RENDER_CANCELLED".equals(refused.code())) return true;
        }
        return false;
    }

    private static boolean isProviderTimeout(Throwable failure) {
        return failure instanceof TimeoutException
                || failure instanceof ProviderHandoffFailure handoff
                && handoff.getCause() instanceof TimeoutException;
    }

    private static boolean hasDefinitiveProviderOutcome(ProcessingOutcome outcome) {
        return outcome != null && outcome.submission() != null
                && outcome.submission().finality() != AttemptFinality.UNKNOWN;
    }

    private static boolean successFinalizationFenceLost(
            Cancellation cancellation,
            ProcessingContext.MonotonicDeadline jobBudget,
            boolean definitiveProviderOutcome) {
        return jobBudget.expired() || cancellation.cancelled() && !definitiveProviderOutcome;
    }

    private ProcessingJob unknownAfterSuccessfulFinalization(
            ProcessingJob expected,
            Cancellation cancellation) {
        if (cancellation.cancelled()) {
            return transition(expected, JobStatus.OUTCOME_UNKNOWN,
                    Map.of(),
                    "PROCESSING_CANCELLED_UNCONFIRMED");
        }
        cancellation.cancel();
        return transition(expected, JobStatus.OUTCOME_UNKNOWN,
                Map.of(),
                "PROCESSING_OUTCOME_UNKNOWN");
    }

    private static Map<String, Object> governedStreamMetadata(
            Map<String, Object> source,
            MediaGovernanceContext governance,
            ConsentDecision consent) {
        Map<String, Object> metadata = new LinkedHashMap<>(source == null ? Map.of() : source);
        metadata.put(META_CONSENT_ID, governance.consentId());
        metadata.put(META_PURPOSE, governance.purpose());
        metadata.put(META_CLASSIFICATION, governance.classification().name());
        metadata.put(META_RESIDENCY, governance.residency());
        metadata.put(META_ALLOWED_REGIONS, List.copyOf(governance.allowedRegions()));
        metadata.put(META_EXTERNAL_ALLOWED, governance.externalProcessingAllowed());
        metadata.put(META_RETENTION_POLICY, governance.retentionPolicy());
        metadata.put(META_PROVIDER_RETENTION_ALLOWED, governance.providerRetentionAllowed());
        metadata.put(META_BIOMETRIC_ALLOWED, governance.biometricProcessingAllowed());
        metadata.put(META_BIOMETRIC_BASIS, governance.biometricProcessingBasis());
        metadata.put(META_BIOMETRIC_SENSITIVITY, governance.biometricSensitivity().name());
        metadata.put(META_AUTOMATION_RISK, governance.automationRisk().name());
        metadata.put(META_CONSENT_VERIFIED, consent.verified());
        metadata.put(META_CONSENT_AUTHORITY, consent.authorityId());
        metadata.put(META_CONSENT_VERIFIED_AT, consent.verifiedAt().toString());
        if (consent.expiresAt() != null) {
            metadata.put(META_CONSENT_EXPIRES_AT, consent.expiresAt().toString());
        }
        metadata.put(META_CONSENT_ALLOWED_PURPOSES, List.copyOf(consent.allowedPurposes()));
        metadata.put(META_CONSENT_ALLOWED_REGIONS, List.copyOf(consent.allowedRegions()));
        metadata.put(META_CONSENT_EXTERNAL_ALLOWED, consent.externalProcessingAllowed());
        metadata.put(META_CONSENT_BIOMETRIC_ALLOWED, consent.biometricProcessingAllowed());
        metadata.put(META_CONSENT_ALLOWED_PROVIDER_RETENTION,
                consent.allowedProviderRetention().stream().map(Enum::name).toList());
        return Map.copyOf(metadata);
    }

    private static MediaGovernanceContext governanceFromSession(StreamSession session) {
        Map<String, Object> metadata = session.metadata();
        return new MediaGovernanceContext(
                text(metadata.get(META_CONSENT_ID)),
                defaultText(metadata.get(META_PURPOSE), "unspecified"),
                enumValue(metadata.get(META_CLASSIFICATION), DataClassification.class, DataClassification.INTERNAL),
                defaultText(metadata.get(META_RESIDENCY), "unspecified"),
                stringSet(metadata.get(META_ALLOWED_REGIONS)),
                booleanValue(metadata.get(META_EXTERNAL_ALLOWED)),
                defaultText(metadata.get(META_RETENTION_POLICY), "service-default"),
                booleanValue(metadata.get(META_PROVIDER_RETENTION_ALLOWED)),
                booleanValue(metadata.get(META_BIOMETRIC_ALLOWED)),
                text(metadata.get(META_BIOMETRIC_BASIS)),
                enumValue(metadata.get(META_BIOMETRIC_SENSITIVITY),
                        BiometricSensitivity.class, BiometricSensitivity.NONE),
                enumValue(metadata.get(META_AUTOMATION_RISK), AutomationRisk.class, AutomationRisk.ASSISTIVE));
    }

    private static ConsentDecision consentFromSession(StreamSession session) {
        Map<String, Object> metadata = session.metadata();
        boolean verified = booleanValue(metadata.get(META_CONSENT_VERIFIED));
        String authorityId = text(metadata.get(META_CONSENT_AUTHORITY));
        String consentId = text(metadata.get(META_CONSENT_ID));
        Instant verifiedAt = instantOrEpoch(metadata.get(META_CONSENT_VERIFIED_AT));
        Instant expiresAt = nullableInstant(metadata.get(META_CONSENT_EXPIRES_AT));
        ConsentDecision decision = new ConsentDecision(
                verified,
                authorityId,
                consentId,
                verifiedAt,
                expiresAt,
                stringSet(metadata.get(META_CONSENT_ALLOWED_PURPOSES)),
                stringSet(metadata.get(META_CONSENT_ALLOWED_REGIONS)),
                booleanValue(metadata.get(META_CONSENT_EXTERNAL_ALLOWED)),
                booleanValue(metadata.get(META_CONSENT_BIOMETRIC_ALLOWED)),
                enumSet(metadata.get(META_CONSENT_ALLOWED_PROVIDER_RETENTION),
                        com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.class));
        if (session.providerId() != null && !session.providerId().isBlank()
                && verified && decision.authorityId().isBlank()) {
            throw new IllegalStateException("Persisted Media consent evidence is incomplete");
        }
        return decision;
    }

    private StreamSession requireStream(String tenantId, String sessionId) {
        return streamStore.find(tenantId, sessionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Media stream session not found: " + sessionId));
    }

    private static ProcessingJob cancellationRequested(
            ProcessingJob current,
            CancellationOutcome outcome) {
        Map<String, Object> result = new LinkedHashMap<>(current.result());
        result.put("cancellationOutcome", outcome.name());
        result.put("cancellationRequestedAt", Instant.now().toString());
        return new ProcessingJob(
                current.jobId(), current.requestId(), current.tenantId(), current.principalId(), current.artifactId(),
                current.jobType(), current.providerId(), current.status(), current.createdAt(), current.startedAt(),
                current.completedAt(), Map.copyOf(result), current.failureCode(), current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
    }

    private static ProcessingJob transition(
            ProcessingJob current,
            JobStatus status,
            Map<String, Object> result,
            String failureCode) {
        return transition(current, current.providerId(), status, result, failureCode);
    }

    private static ProcessingJob transition(
            ProcessingJob current,
            String providerId,
            JobStatus status,
            Map<String, Object> result,
            String failureCode) {
        Map<String, Object> durableResult = new LinkedHashMap<>(result == null ? Map.of() : result);
        // Cancellation replay identity belongs to the job lifecycle row. Worker terminal
        // projections must retain it so an uncertain DEV_ONLY response can be reconciled after
        // a concurrent completion or restart without redispatching cancellation.
        Object cancellation = current.result().get("devOnlyCancellation");
        if (cancellation != null) durableResult.putIfAbsent("devOnlyCancellation", cancellation);
        Object canonicalCancellation = current.result().get("cancellationRequest");
        if (canonicalCancellation != null) durableResult.putIfAbsent("cancellationRequest", canonicalCancellation);
        return new ProcessingJob(
                current.jobId(), current.requestId(), current.tenantId(), current.principalId(), current.artifactId(),
                current.jobType(), providerId, status, current.createdAt(), current.startedAt(),
                Instant.now(), Map.copyOf(durableResult), failureCode, current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
    }

    private static boolean terminal(JobStatus status) {
        return status == JobStatus.COMPLETED
                || status == JobStatus.FAILED
                || status == JobStatus.CANCELLED
                || status == JobStatus.OUTCOME_UNKNOWN;
    }

    private static void requirePrincipal(String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw new SecurityException("Authenticated principal is required");
        }
    }

    private static void cancelTimedOutStreamFrame(
            StreamControl control,
            CompletableFuture<StreamAck> future) {
        control.cancellation().cancel();
        future.cancel(true);
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) current = current.getCause();
        return current;
    }

    private static <T> void register(
            List<T> providers,
            T provider,
            java.util.function.Function<T, String> id) {
        String providerId = canonical(id.apply(provider));
        if (providers.stream().anyMatch(existing -> canonical(id.apply(existing)).equals(providerId))) {
            throw new IllegalStateException("Duplicate Media provider ID: " + providerId);
        }
        providers.add(provider);
    }

    /**
     * Binds Media source-authority candidates to the one launcher-owned Shared engine. Unaware candidates are not
     * admitted through this source-rights path because their evaluation policy cannot be verified here.
     */
    static List<MediaSourceAuthorizationContracts.Authority> loadSourceAuthorizationAuthorities(
            MediaSharedPolicyRuntime sharedPolicyRuntime) {
        if (sharedPolicyRuntime == null) return List.of();
        List<MediaSourceAuthorizationContracts.Authority> authorities = new ArrayList<>();
        MediaSourceAuthorizationContracts.Authority configuring = null;
        try {
            for (ServiceLoader.Provider<MediaSourceAuthorizationContracts.Authority> provider
                    : ServiceLoader.load(MediaSourceAuthorizationContracts.Authority.class).stream().toList()) {
                configuring = provider.get();
                if (!(configuring instanceof MediaPolicyEngineAware aware)) {
                    MediaSourceAuthorizationContracts.Authority unconfigured = configuring;
                    configuring = null;
                    closeUnselected(List.of(unconfigured), null);
                    continue;
                }
                aware.configurePolicyEngine(sharedPolicyRuntime.engine(), sharedPolicyRuntime.policyVersion());
                register(authorities, configuring, MediaSourceAuthorizationContracts.Authority::authorityId);
                configuring = null;
            }
        } catch (RuntimeException | java.util.ServiceConfigurationError invalidProvider) {
            if (configuring != null && !authorities.contains(configuring)) {
                try {
                    closeUnselected(List.of(configuring), null);
                } catch (RuntimeException closeFailure) {
                    invalidProvider.addSuppressed(closeFailure);
                }
            }
            try {
                closeUnselected(authorities, null);
            } catch (RuntimeException closeFailure) {
                invalidProvider.addSuppressed(closeFailure);
            }
            throw new IllegalStateException("Failed to load Media source authorization providers", invalidProvider);
        }
        return List.copyOf(authorities);
    }

    /** Loads exactly one installed, ready profile owner; an absent, ambiguous, or unready set remains unselected. */
    static com.ghatana.media.runtime.MediaTranscodeProfileAuthority loadOptionalTranscodeProfileAuthority() {
        List<com.ghatana.media.runtime.MediaTranscodeProfileAuthority> candidates = new ArrayList<>();
        com.ghatana.media.runtime.MediaTranscodeProfileAuthority constructing = null;
        boolean candidatesCloseAttempted = false;
        try {
            for (ServiceLoader.Provider<com.ghatana.media.runtime.MediaTranscodeProfileAuthority> provider
                    : ServiceLoader.load(com.ghatana.media.runtime.MediaTranscodeProfileAuthority.class)
                            .stream().toList()) {
                constructing = provider.get();
                candidates.add(constructing);
                constructing = null;
            }
            if (candidates.size() != 1) {
                candidatesCloseAttempted = true;
                closeTranscodeProfileCandidates(candidates);
                return null;
            }
            var selected = candidates.getFirst();
            boolean ready;
            try {
                ready = selected.ready();
            } catch (RuntimeException unavailable) {
                ready = false;
            }
            if (!ready) {
                candidatesCloseAttempted = true;
                closeTranscodeProfileCandidates(candidates);
                return null;
            }
            return selected;
        } catch (RuntimeException | ServiceConfigurationError invalidProvider) {
            if (constructing != null && !candidates.contains(constructing)) {
                try {
                    closeUnselected(List.of(constructing), null);
                } catch (RuntimeException closeFailure) {
                    invalidProvider.addSuppressed(closeFailure);
                }
            }
            if (!candidatesCloseAttempted) {
                try {
                    closeTranscodeProfileCandidates(candidates);
                } catch (RuntimeException closeFailure) {
                    invalidProvider.addSuppressed(closeFailure);
                }
            }
            throw new IllegalStateException("Failed to load Media transcode profile authority", invalidProvider);
        }
    }

    private static void closeTranscodeProfileCandidates(
            List<com.ghatana.media.runtime.MediaTranscodeProfileAuthority> candidates) {
        RuntimeException firstFailure = null;
        for (var candidate : candidates) {
            if (candidate instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception failure) {
                    if (firstFailure == null) {
                        firstFailure = new IllegalStateException(
                                "Failed to close a rejected Media transcode profile authority", failure);
                    } else {
                        firstFailure.addSuppressed(failure);
                    }
                }
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    private static <T> void closeUnselected(List<T> candidates, T selected) {
        for (T candidate : candidates) {
            if (candidate != selected && candidate instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception failure) {
                    throw new IllegalStateException(
                            "Failed to close an unselected Media runtime component", failure);
                }
            }
        }
    }

    private static <T> List<T> loadUnique(
            Class<T> type,
            java.util.function.Function<T, String> id) {
        Map<String, T> values = new LinkedHashMap<>();
        for (T value : ServiceLoader.load(type)) {
            String key = canonical(id.apply(value));
            if (values.putIfAbsent(key, value) != null) {
                throw new IllegalStateException("Duplicate Media runtime component ID: " + key);
            }
        }
        return values.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue).toList();
    }

    private static <T> List<T> append(List<T> values, T value) {
        List<T> result = new ArrayList<>(values);
        result.add(value);
        return List.copyOf(result);
    }

    private static MediaConsentAuthority selectConsentAuthority(
            List<MediaConsentAuthority> authorities,
            String configuredId,
            boolean productionLike,
            boolean required) {
        List<MediaConsentAuthority> ready = authorities.stream()
                .filter(MediaConsentAuthority::ready)
                .sorted(Comparator.comparing(authority -> canonical(authority.authorityId())))
                .toList();
        if (!configuredId.isBlank()) {
            ready = ready.stream()
                    .filter(authority -> canonical(authority.authorityId()).equals(configuredId))
                    .toList();
        }
        if (!required && ready.isEmpty()) return null;
        if (ready.size() != 1) {
            throw new IllegalStateException(
                    "Expected exactly one ready Media consent authority, found " + ready.size());
        }
        MediaConsentAuthority selected = ready.getFirst();
        if (productionLike && !selected.productionEligible()) {
            throw new IllegalStateException("Media consent authority is not production eligible");
        }
        return selected;
    }

    private static MediaSourceAuthorizationContracts.Authority selectOptionalSourceAuthorizationAuthority(
            List<MediaSourceAuthorizationContracts.Authority> authorities,
            String configuredId) {
        List<MediaSourceAuthorizationContracts.Authority> ready = authorities.stream()
                .filter(authority -> {
                    try { return authority.ready(); }
                    catch (RuntimeException unavailable) { return false; }
                })
                .sorted(Comparator.comparing(authority -> canonical(authority.authorityId())))
                .toList();
        if (!configuredId.isBlank()) {
            ready = ready.stream()
                    .filter(authority -> canonical(authority.authorityId()).equals(configuredId))
                    .toList();
        }
        if (ready.isEmpty()) return null;
        if (ready.size() != 1) {
            throw new IllegalStateException(
                    "Expected at most one ready Media source authorization authority, found " + ready.size());
        }
        // Production qualification is checked at operation admission, so an unavailable STT
        // authority does not prevent unrelated Media surfaces from starting.
        return ready.getFirst();
    }

    private static MediaTranscriptStore selectOptionalTranscriptStore(List<MediaTranscriptStore> stores) {
        if (stores.isEmpty()) return null;
        if (stores.size() != 1) {
            throw new IllegalStateException(
                    "Expected at most one canonical Media transcript store, found " + stores.size());
        }
        return stores.getFirst();
    }

    private static <T> T selectStore(
            List<T> stores,
            String configuredId,
            boolean productionLike,
            String kind) {
        java.util.function.Function<T, String> id = value -> {
            if (value instanceof MediaArtifactStore store) return store.storeId();
            if (value instanceof MediaJobStore store) return store.storeId();
            return ((MediaStreamSessionStore) value).storeId();
        };
        java.util.function.Predicate<T> ready = value -> {
            if (value instanceof MediaArtifactStore store) return store.ready();
            if (value instanceof MediaJobStore store) return store.ready();
            return ((MediaStreamSessionStore) value).ready();
        };
        java.util.function.Predicate<T> eligible = value -> {
            if (value instanceof MediaArtifactStore store) return store.productionEligible();
            if (value instanceof MediaJobStore store) return store.productionEligible();
            return ((MediaStreamSessionStore) value).productionEligible();
        };
        java.util.function.Predicate<T> durable = value -> {
            if (value instanceof MediaArtifactStore store) return store.durable();
            if (value instanceof MediaJobStore store) return store.durable();
            return ((MediaStreamSessionStore) value).durable();
        };
        List<T> candidates = stores.stream().filter(ready).toList();
        if (!configuredId.isBlank()) {
            candidates = candidates.stream()
                    .filter(value -> canonical(id.apply(value)).equals(configuredId)).toList();
        }
        if (candidates.size() != 1) {
            throw new IllegalStateException(
                    "Expected exactly one Media " + kind + " store, found " + candidates.size());
        }
        T selected = candidates.getFirst();
        if (productionLike && !durable.test(selected)) {
            throw new IllegalStateException("Media " + kind + " store is not durable");
        }
        if (productionLike && !eligible.test(selected)) {
            throw new IllegalStateException("Media " + kind + " store is not production eligible");
        }
        if (productionLike && "job".equals(kind) && selected instanceof MediaJobStore jobStore) {
            requireAtomicAcceptedLifecycleEventStore(jobStore, true);
        }
        return selected;
    }

    static void requireAtomicAcceptedLifecycleEventStore(MediaJobStore jobStore, boolean productionLike) {
        if (productionLike && !jobStore.supportsAtomicAcceptedLifecycleEvent()) {
            throw new IllegalStateException(
                    "Media job store does not support atomic accepted lifecycle event persistence");
        }
    }

    private static String connectionToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("connection token is required");
        }
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    private static String streamKey(String tenantId, String sessionId) {
        return tenantId.length() + ":" + tenantId + ':' + sessionId.length() + ':' + sessionId;
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media Runtime is closed");
    }

    /** Release one per-tenant slot and drop the map entry once the tenant drains fully. */
    private void releaseTenantPermit(String tenantId, Semaphore tenantPermits) {
        if (tenantPermits == null) return;
        tenantPermits.release();
        if (tenantPermits.availablePermits() == config.maximumConcurrentJobsPerTenant()) {
            tenantConcurrency.remove(tenantId, tenantPermits);
        }
    }

    private static String canonicalOptional(String value) {
        return value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static String canonical(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("component ID is required");
        }
        return value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String defaultText(Object value, String fallback) {
        String text = text(value);
        return text.isBlank() ? fallback : text;
    }

    private static boolean booleanValue(Object value) {
        return value instanceof Boolean bool && bool;
    }

    private static <E extends Enum<E>> E enumValue(
            Object value, Class<E> type, E fallback) {
        String text = text(value);
        if (text.isBlank()) return fallback;
        try {
            return Enum.valueOf(type, text.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalStateException(
                    "Persisted Media governance enum is malformed: " + type.getSimpleName(), failure);
        }
    }

    private static Set<String> stringSet(Object value) {
        if (!(value instanceof Iterable<?> iterable)) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (Object item : iterable) {
            String text = text(item).toLowerCase(java.util.Locale.ROOT);
            if (!text.isBlank()) result.add(text);
        }
        return Set.copyOf(result);
    }

    private static <E extends Enum<E>> Set<E> enumSet(Object value, Class<E> type) {
        if (!(value instanceof Iterable<?> iterable)) return Set.of();
        LinkedHashSet<E> result = new LinkedHashSet<>();
        for (Object item : iterable) result.add(enumValue(item, type, null));
        return Set.copyOf(result);
    }

    private static Instant instantOrEpoch(Object value) {
        Instant parsed = nullableInstant(value);
        return parsed == null ? Instant.EPOCH : parsed;
    }

    private static Instant nullableInstant(Object value) {
        String text = text(value);
        if (text.isBlank()) return null;
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException failure) {
            throw new IllegalStateException("Persisted Media consent timestamp is malformed", failure);
        }
    }

    private static RuntimeException close(
            AutoCloseable closeable,
            RuntimeException current) {
        try {
            closeable.close();
            return current;
        } catch (Exception failure) {
            RuntimeException wrapped = failure instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException("Media Runtime resource close failed", failure);
            if (current == null) return wrapped;
            current.addSuppressed(wrapped);
            return current;
        }
    }

    private static void safeClose(AutoCloseable closeable, RuntimeException primary) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception failure) {
            primary.addSuppressed(failure);
        }
    }

    private record JobControl(
            Cancellation cancellation,
            CompletableFuture<?> future) { }

    private static final class RecorderWorkerFuture<T> extends CompletableFuture<T> {
        private final MediaDevRenderAdmission.Permit permit;
        private final AtomicReference<Future<?>> worker = new AtomicReference<>();

        private RecorderWorkerFuture(MediaDevRenderAdmission.Permit permit) {
            this.permit = Objects.requireNonNull(permit, "permit");
        }

        private void attach(Future<?> task) {
            if (!worker.compareAndSet(null, Objects.requireNonNull(task, "task"))) {
                throw new IllegalStateException("recorder render worker was already attached");
            }
            if (isCancelled()) {
                task.cancel(true);
                permit.close();
            }
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            if (cancelled) {
                Future<?> task = worker.get();
                if (task != null) task.cancel(mayInterruptIfRunning);
                permit.close();
            }
            return cancelled;
        }
    }

    private record ProcessingOutcome(
            MediaProcessingProvider provider,
            ConsentDecision consent,
            Map<String, Object> result,
            ProviderSubmission submission) { }

    private static final class ProviderDispatchNotStartedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private ProviderDispatchNotStartedException(Throwable cause) {
            super("Media provider dispatch was blocked before provider I/O", cause);
        }
    }

    private static final class PreDispatchNoEffectException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private PreDispatchNoEffectException(Throwable cause) {
            super("Media policy denied before provider handoff", cause);
        }
    }

    private static final class PreDispatchDeadlineExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private PreDispatchDeadlineExceededException() {
            super("Media job deadline expired before provider handoff");
        }
    }

    static final class WorkloadDelegationDeniedException extends SecurityException {
        private static final long serialVersionUID = 1L;
        WorkloadDelegationDeniedException() {
            super("Shared denied the exact current Media job delegation");
        }
    }

    static final class WorkloadDelegationConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        WorkloadDelegationConflictException() {
            super("Shared workload delegation is expired or conflicts with the persisted job attempt");
        }
    }

    static final class WorkloadDelegationUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        WorkloadDelegationUnavailableException() {
            super("Shared workload delegation is unavailable");
        }
    }

    private static final class WorkloadDelegationLostBeforeArtifactEffectException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private WorkloadDelegationLostBeforeArtifactEffectException() {
            super("Shared workload delegation is no longer current before artifact registration");
        }
    }

    private static final class ProviderHandoffFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private ProviderHandoffFailure(Throwable cause) {
            super("Media provider handoff failed with outcome unconfirmed", cause);
        }
    }

    private static final class MediaAuthorizationDeniedException extends SecurityException {
        private static final long serialVersionUID = 1L;
        private final String reasonCode;

        private MediaAuthorizationDeniedException(String reasonCode, String message, Throwable cause) {
            super(message, cause);
            this.reasonCode = java.util.Objects.requireNonNull(reasonCode, "reasonCode");
        }

        private String reasonCode() { return reasonCode; }
    }

    private record StreamControl(
            Cancellation cancellation,
            MediaStreamingProvider provider,
            MediaGovernanceContext governance,
            ConsentDecision consent) { }
}
