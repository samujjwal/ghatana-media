package com.ghatana.media.launcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import com.sun.net.httpserver.HttpHandler;

/**
 * Standalone Media Runtime service launcher.
 *
 * @doc.type class
 * @doc.purpose Provide Media Launcher behavior
 * @doc.layer product
 * @doc.pattern Bootstrap
 */
public final class MediaLauncher {
    private static final Logger log = LoggerFactory.getLogger(MediaLauncher.class);

    private MediaLauncher() { }

    public static void main(String[] args) {
        run(com.ghatana.media.runtime.MediaSttLanguageQualification.Registry.empty());
    }

    /** Start with language qualifications supplied by a trusted programmatic composition owner. */
    public static void run(com.ghatana.media.runtime.MediaSttLanguageQualification.Registry languageQualifications) {
        Map<String, String> environment = System.getenv();
        boolean qualityWorkerMode = MediaDevQualityWorkerGate.enabled(environment);
        MediaDevQualityWorkerGate.Bootstrap qualityWorkerBootstrap = qualityWorkerMode
                ? MediaDevQualityWorkerGate.readBootstrap(System.in) : null;
        MediaRuntimeConfig config = MediaRuntimeConfig.fromEnvironment(environment);
        if (!config.runtimeEnabled()) {
            log.info("Media Runtime is disabled; no stores, providers, consent administration, privacy maintenance, or transport will start");
            return;
        }

        MediaRuntime runtime = MediaRuntime.compose(environment, languageQualifications);
        MediaPrivacyMaintenanceRuntime privacyMaintenance = null;
        MediaConsentAdministrationRuntime consentAdministration = null;
        MediaCaptionRuntime captions = null;
        MediaDevProjectTimelineRuntime devProjectTimeline = null;
        MediaDevReviewRuntime devReview = null;
        MediaDevDeliveryRuntime devDelivery = null;
        MediaDevRightsRuntime devRights = null;
        MediaDevIntakeRuntime devIntake = null;
        MediaDevRequestLedger devLedger = null;
        MediaDevSpeechRuntime devSpeech = null;
        MediaDevQualityOptimizationRuntime devQuality = null;
        MediaDevQualityOptimizationSupervisor qualitySupervisor = null;
        MediaDevRegionEditRuntime devRegionEdit = null;
        MediaDevErasureRuntime devErasure = null;
        MediaCaptureSourceServer captureSource = null;
        try {
            privacyMaintenance = MediaPrivacyMaintenanceRuntime.compose(environment);
            consentAdministration = MediaConsentAdministrationRuntime.compose(environment);
            captions = MediaCaptionRuntime.compose(environment);
            devProjectTimeline = MediaDevProjectTimelineRuntime.compose(environment);
            devReview = MediaDevReviewRuntime.compose(environment, runtime, devProjectTimeline);
            devRights = MediaDevRightsRuntime.compose(environment, runtime);
            runtime.configureVerifiedLicenseIngestion(environment,
                    devRights == null ? null : devRights.authority());
            captureSource = MediaCaptureSourceServer.compose(environment, runtime,
                    devRights == null ? null : devRights.resolver()).orElse(null);
            MediaCaptureSourceServer finalCaptureSource = captureSource;
            devIntake = MediaDevIntakeRuntime.compose(environment, runtime,
                    devRights == null ? null : devRights.resolver());
            MediaDevIntakeRuntime finalDevIntake = devIntake;
            devDelivery = MediaDevDeliveryRuntime.compose(environment, runtime,
                    devRights == null ? null : devRights.resolver());
            // One durable request ledger for every DEV_ONLY model lane (speech, captions, vision tracking/ROI, grounded).
            boolean devModelLanes = devProjectTimeline != null
                    || !environment.getOrDefault(MediaLocalVisionComposition.MODELS_ROOT_ENV, "").isBlank()
                    || !environment.getOrDefault(MediaDevProjectRenderRuntime.FFMPEG_ENV, "").isBlank();
            devLedger = devModelLanes ? MediaDevRequestLedger.compose(environment) : null;
            MediaDevRequestLedger finalDevLedger = devLedger;
            devQuality = devLedger == null ? null : MediaDevQualityOptimizationRuntime.compose(runtime, environment,
                    devRights == null ? null : devRights.resolver(), devLedger, devRights);
            if (qualityWorkerMode && devQuality == null) {
                throw new IllegalStateException("the supervised quality worker requires the J-19 runtime");
            }
            qualitySupervisor = devQuality == null || qualityWorkerMode
                    ? null : new MediaDevQualityOptimizationSupervisor(environment);
            MediaDevQualityOptimizationSupervisor finalQualitySupervisor = qualitySupervisor;
            MediaDevQualityOptimizationRuntime finalDevQuality = devQuality;
            devRegionEdit = devLedger == null ? null : MediaDevRegionEditRuntime.compose(runtime, environment,
                    devRights == null ? null : devRights.resolver(), devLedger, devRights);
            MediaDevRegionEditRuntime finalDevRegionEdit = devRegionEdit;
            if (devReview != null && devIntake != null) devReview.attachLineages(devIntake);
            if (devDelivery != null && devReview != null) {
                MediaDevReviewRuntime gateReview = devReview;
                devDelivery.requireReview(gateReview::deliveryAdmission);
            }
            devErasure = MediaDevErasureRuntime.compose(environment, devLedger, devDelivery, null);
            MediaDevErasureRuntime finalDevErasure = devErasure;
            MediaPrivacyMaintenanceRuntime finalPrivacyMaintenance = privacyMaintenance;
            MediaConsentAdministrationRuntime finalConsentAdministration = consentAdministration;
            MediaCaptionRuntime finalCaptions = captions;
            MediaDevProjectTimelineRuntime finalDevProjectTimeline = devProjectTimeline;
            MediaDevReviewRuntime finalDevReview = devReview;
            MediaDevDeliveryRuntime finalDevDelivery = devDelivery;
            MediaDevRightsRuntime finalDevRights = devRights;
            MediaDevCompositeRenderRuntime devComposite = MediaDevCompositeRenderRuntime.compose(runtime,
                    finalDevProjectTimeline, finalCaptions, environment,
                    finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger);
            MediaDevCompositeRenderRuntime finalDevComposite = devComposite;
            MediaDevFileNarrationApprovalRuntime devFileNarrationApprovals =
                    MediaDevFileNarrationApprovalRuntime.compose(environment, runtime, finalDevProjectTimeline,
                            finalDevRights, finalDevComposite);
            MediaDevFileNarrationApprovalRuntime finalDevFileNarrationApprovals = devFileNarrationApprovals;
            MediaDevAnimationRuntime devAnimation = finalDevLedger == null ? null
                    : MediaDevAnimationRuntime.compose(runtime, environment,
                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger,
                            finalDevProjectTimeline);
            MediaDevRigRuntime devRig = finalDevLedger == null ? null
                    : MediaDevRigRuntime.compose(runtime, environment,
                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger);
            MediaDevStoryboardRuntime devStoryboards = MediaDevStoryboardRuntime.compose(runtime, environment,
                    finalDevProjectTimeline, devComposite, devAnimation,
                    finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger, finalDevReview);
            devSpeech = finalDevProjectTimeline == null ? null
                    : MediaDevSpeechRuntime.compose(runtime, System.getenv(),
                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger)
                            .withDerivedRights(finalDevRights);
            MediaDevSpeechRuntime finalDevSpeech = devSpeech;
            MediaDevCaptionRuntime devCaptions = finalDevProjectTimeline == null ? null
                    : MediaDevCaptionRuntime.compose(runtime, finalDevRights == null ? null : finalDevRights.resolver(),
                            finalDevReview, finalDevLedger);
            MediaSpeechGrpcServer speechGrpc = MediaSpeechGrpcServer.compose(environment, runtime, devSpeech, devCaptions,
                    finalDevProjectTimeline == null ? java.util.Optional.empty()
                            : finalDevProjectTimeline.workspaceSelectionStore()).orElse(null);
            runtime.observeDevSpeechGrpc(speechGrpc);
            MediaDevLiveSessionRuntime finalDevLive = finalDevRights == null ? null
                    : MediaDevLiveSessionRuntime.compose(runtime, environment, finalDevRights.resolver());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                RuntimeException failure = null;
                if (speechGrpc != null) {
                    try { speechGrpc.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalCaptureSource != null) {
                    try { finalCaptureSource.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalQualitySupervisor != null) {
                    try { finalQualitySupervisor.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (devStoryboards != null) {
                    try { devStoryboards.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevLive != null) {
                    try { finalDevLive.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevSpeech != null) {
                    try { finalDevSpeech.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevErasure != null) {
                    try { finalDevErasure.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevQuality != null) {
                    try { finalDevQuality.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevLedger != null) {
                    try { finalDevLedger.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevDelivery != null) {
                    try { finalDevDelivery.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevRegionEdit != null) {
                    try { finalDevRegionEdit.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevIntake != null) {
                    try { finalDevIntake.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevFileNarrationApprovals != null) {
                    try { finalDevFileNarrationApprovals.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevReview != null) {
                    try { finalDevReview.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevComposite != null) {
                    try { finalDevComposite.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalDevProjectTimeline != null) {
                    try { finalDevProjectTimeline.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (finalCaptions != null) {
                    try { finalCaptions.close(); }
                    catch (RuntimeException cleanupFailure) {
                        failure = appendShutdownFailure(failure, cleanupFailure);
                    }
                }
                if (finalConsentAdministration != null) {
                    try { finalConsentAdministration.close(); }
                    catch (RuntimeException cleanupFailure) {
                        failure = appendShutdownFailure(failure, cleanupFailure);
                    }
                }
                if (finalPrivacyMaintenance != null) {
                    try { finalPrivacyMaintenance.close(); }
                    catch (RuntimeException cleanupFailure) {
                        failure = appendShutdownFailure(failure, cleanupFailure);
                    }
                }
                try { runtime.close(); }
                catch (RuntimeException cleanupFailure) {
                    failure = appendShutdownFailure(failure, cleanupFailure);
                }
                if (finalDevRights != null) {
                    try { finalDevRights.close(); }
                    catch (RuntimeException cleanupFailure) { failure = appendShutdownFailure(failure, cleanupFailure); }
                }
                if (failure != null) log.error("Media Runtime shutdown failed", failure);
            }, "media-runtime-shutdown"));

            log.info("Media identity: OIDC {}",
                    com.ghatana.media.launcher.oidc.OidcConfig.fromEnvironment(environment)
                            .map(oidc -> "enabled issuer=" + oidc.issuer() + " audience=" + oidc.audience())
                            .orElse("not configured (DEV_ONLY/legacy mechanisms only)"));
            MediaCaptionRuntime captionRuntime = captions;
            log.info(
                    "Starting Media Runtime HTTP service port={} profile={} providers={} privacyMaintenance={} consentAdministration={} captionRuntime={} devProjectTimeline={}",
                    config.httpPort(), config.profile(), runtime.providerIds(),
                    privacyMaintenance == null ? "not-configured" : privacyMaintenance.maintenanceId(),
                    consentAdministration == null ? "not-configured" : consentAdministration.administrationId(),
                    captions == null ? "not-configured" : "ready",
                    devProjectTimeline == null ? "disabled" : "DEV_ONLY-ready");
            MediaHttpHandler mediaHandler = new MediaHttpHandler(runtime,
                                    consentAdministration == null ? null : consentAdministration.administration(),
                                    captions, finalDevProjectTimeline, finalDevReview,
                                    finalDevProjectTimeline == null ? null : new MediaDevCreativeOutputRuntime(runtime)).withDevDelivery(finalDevDelivery).withDevRights(finalDevRights)
                                    .withDevFileNarrationApprovals(finalDevFileNarrationApprovals)
                                    .withDevIntake(finalDevIntake)
                                    .withDevErasure(finalDevErasure, "true".equalsIgnoreCase(
                                            environment.getOrDefault("MEDIA_DEV_ERASURE_REQUIRE_OIDC", "false")))
                                    .withDevSpeech(finalDevSpeech)
                                    .withDevRequestOutcomes(finalDevLedger)
                                    .withDevComposite(devComposite)
                                    .withDevStoryboards(devStoryboards)
                                    .withDevDub(finalDevSpeech == null ? null
                                            : MediaDevDubbingComposition.compose(runtime, environment, System.getenv(),
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevLedger, finalDevSpeech, finalDevRights))
                                    .withDevGrounded(MediaDevGroundedComposition.compose(runtime, environment,
                                            System.getenv(), finalDevRights == null ? null : finalDevRights.resolver(),
                                            finalDevLedger))
                                    .withDevAudio(finalDevProjectTimeline == null ? null
                                            : MediaDevAudioRestorationRuntime.compose(runtime, environment,
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevLedger, finalDevRights))
                                    .withDevLiveSessions(finalDevLive)
                                    .withDevMasters(finalDevLedger == null ? null
                                            : MediaDevMasterRuntime.compose(runtime, environment,
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevLedger, finalDevRights))
                                    .withDevCaptions(devCaptions,
                                            "true".equalsIgnoreCase(environment.getOrDefault(
                                                    MediaDevCaptionRuntime.REVIEW_REQUIRED_ENV, "false")))
                                    .withDevVideo(finalDevLedger == null ? null
                                            : MediaDevVideoRuntime.compose(runtime, environment,
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevLedger, finalDevRights))
                                    .withDevSimulation(finalDevLedger == null ? null
                                            : MediaDevSimulationRuntime.compose(runtime, environment, finalDevLedger))
                                    .withDevQuality(finalDevQuality, finalQualitySupervisor)
                                    .withDevAnimation(devAnimation)
                                    .withDevReferenceScenes(MediaDevReferenceSceneRuntime.compose(runtime,
                                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger,
                                            finalDevRights, MediaDevReferenceVideoCodec.compose(environment)))
                                    .withDevRig(devRig)
                                    .withDevRegionEdit(finalDevRegionEdit)
                                    .withDevVision(MediaLocalVisionComposition.engineFrom(environment)
                                            .map(engine -> {
                                                MediaDevVisionRuntime devVision = new MediaDevVisionRuntime(runtime, engine,
                                                        MediaDevFfmpegFrameExtractor.from(environment),
                                                        finalDevRights == null ? null : finalDevRights.resolver())
                                                        .withLedger(finalDevLedger);
                                                return devVision.withTracking(
                                                        MediaDevVisionTrackingRuntime.compose(runtime, devVision, environment,
                                                                finalDevLedger, finalDevRights));
                                            }).orElse(null))
                                    .withDevProviderCatalog(environment);
            requireStartupReadiness(runtime);
            HttpHandler securedHandler = new MediaSecurityFilter(mediaHandler, config.profile(), runtime.transcodeAdmissionMetrics);
            HttpHandler serviceHandler = qualityWorkerMode
                    ? new MediaDevQualityWorkerGate(securedHandler, qualityWorkerBootstrap.secret(),
                            qualityWorkerBootstrap.credentials())
                    : securedHandler;
            if (qualityWorkerMode) {
                MediaHttpService.start("Media J-19 worker",
                        new InetSocketAddress("127.0.0.1", 0), serviceHandler,
                        address -> publishWorkerBoundPort(environment, address));
            } else {
                MediaHttpService.start("Media", new InetSocketAddress(config.httpPort()), serviceHandler, ignored -> { });
            }
        } catch (RuntimeException failure) {
            if (captureSource != null) {
                try { captureSource.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (qualitySupervisor != null) {
                try { qualitySupervisor.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devSpeech != null) {
                try { devSpeech.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devErasure != null) {
                try { devErasure.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devQuality != null) {
                try { devQuality.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devLedger != null) {
                try { devLedger.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devDelivery != null) {
                try { devDelivery.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devRegionEdit != null) {
                try { devRegionEdit.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devIntake != null) {
                try { devIntake.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devReview != null) {
                try { devReview.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (devProjectTimeline != null) {
                try { devProjectTimeline.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (captions != null) {
                try { captions.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (consentAdministration != null) {
                try { consentAdministration.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (privacyMaintenance != null) {
                try { privacyMaintenance.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            try { runtime.close(); }
            catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            if (devRights != null) {
                try { devRights.close(); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            throw failure;
        }
    }

    private static void publishWorkerBoundPort(Map<String, String> environment, InetSocketAddress address) {
        String configured = environment.get(MediaDevQualityWorkerGate.BOUND_PORT_FILE_ENV);
        if (configured == null || configured.isBlank() || address.getPort() < 1) {
            throw new IllegalStateException("the supervised quality worker cannot publish its bound listener");
        }
        try {
            Files.writeString(Path.of(configured), Integer.toString(address.getPort()), StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("the supervised quality worker could not publish its bound listener",
                    failure);
        }
    }

    static void requireStartupReadiness(MediaRuntime runtime) {
        Objects.requireNonNull(runtime, "runtime");
        boolean ready = runtime.config().isolatedDevelopmentExecution()
                ? runtime.coreExecutionReady() : runtime.fullProductReady();
        if (!ready) {
            throw new IllegalStateException("Media Runtime dependencies are not ready: "
                    + runtime.readinessSnapshot());
        }
    }

    static RuntimeException appendShutdownFailure(RuntimeException primary, RuntimeException cleanupFailure) {
        if (primary == null) return cleanupFailure;
        if (primary == cleanupFailure) return primary;
        primary.addSuppressed(cleanupFailure);
        return primary;
    }
}
