package com.ghatana.media.launcher;

import com.ghatana.launcher.ServiceLauncherSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;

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
        Map<String, String> environment = System.getenv();
        MediaRuntimeConfig config = MediaRuntimeConfig.fromEnvironment(environment);
        if (!config.runtimeEnabled()) {
            log.info("Media Runtime is disabled; no stores, providers, consent administration, privacy maintenance, or transport will start");
            return;
        }

        MediaRuntime runtime = MediaRuntime.compose(environment);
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
        MediaDevRegionEditRuntime devRegionEdit = null;
        MediaDevErasureRuntime devErasure = null;
        try {
            privacyMaintenance = MediaPrivacyMaintenanceRuntime.compose(environment);
            consentAdministration = MediaConsentAdministrationRuntime.compose(environment);
            captions = MediaCaptionRuntime.compose(environment);
            devProjectTimeline = MediaDevProjectTimelineRuntime.compose(environment);
            devReview = MediaDevReviewRuntime.compose(environment, runtime, devProjectTimeline);
            devRights = MediaDevRightsRuntime.compose(environment, runtime);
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
            MediaDevQualityOptimizationRuntime finalDevQuality = devQuality;
            devRegionEdit = devLedger == null ? null : MediaDevRegionEditRuntime.compose(runtime, environment,
                    devRights == null ? null : devRights.resolver(), devLedger);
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
                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger);
            MediaDevSpeechRuntime finalDevSpeech = devSpeech;
            MediaDevLiveSessionRuntime finalDevLive = finalDevRights == null ? null
                    : MediaDevLiveSessionRuntime.compose(runtime, environment, finalDevRights.resolver());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                RuntimeException failure = null;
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
                if (finalDevRights != null) {
                    try { finalDevRights.close(); }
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
                                                    finalDevLedger, finalDevSpeech))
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
                                    .withDevCaptions(finalDevProjectTimeline == null ? null
                                            : MediaDevCaptionRuntime.compose(runtime,
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevReview, finalDevLedger),
                                            "true".equalsIgnoreCase(environment.getOrDefault(
                                                    MediaDevCaptionRuntime.REVIEW_REQUIRED_ENV, "false")))
                                    .withDevVideo(finalDevLedger == null ? null
                                            : MediaDevVideoRuntime.compose(runtime, environment,
                                                    finalDevRights == null ? null : finalDevRights.resolver(),
                                                    finalDevLedger, finalDevRights))
                                    .withDevSimulation(finalDevLedger == null ? null
                                            : MediaDevSimulationRuntime.compose(runtime, environment, finalDevLedger))
                                    .withDevQuality(finalDevQuality)
                                    .withDevAnimation(devAnimation)
                                    .withDevReferenceScenes(MediaDevReferenceSceneRuntime.compose(runtime,
                                            finalDevRights == null ? null : finalDevRights.resolver(), finalDevLedger,
                                            finalDevRights))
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
                                                                finalDevLedger));
                                            }).orElse(null))
                                    .withDevProviderCatalog(environment);
            requireStartupReadiness(runtime);
            ServiceLauncherSupport.startHttpService(
                    "Media", config.httpPort(), new MediaSecurityFilter(mediaHandler, config.profile()));
        } catch (RuntimeException failure) {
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
            if (devRights != null) {
                try { devRights.close(); }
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
            throw failure;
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
