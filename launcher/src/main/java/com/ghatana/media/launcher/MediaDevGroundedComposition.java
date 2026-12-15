package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;

import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Host composition of the DEV_ONLY grounded-answer lane. Requires the local vision engine (models root, sidecar URL
 * and token) and absolute FFmpeg/FFprobe paths ({@code MEDIA_DEV_RENDER_FFMPEG}/{@code MEDIA_DEV_RENDER_FFPROBE});
 * the speech child is composed from the verified whisper.cpp install when present and is otherwise reported as an
 * UNAVAILABLE child. Anything else absent yields no routes. The rights resolver defaults to the fail-closed one.
 */
final class MediaDevGroundedComposition {
    private MediaDevGroundedComposition() { }

    static MediaDevGroundedAnswerRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                                 Map<String, String> speechEnvironment,
                                                 RightsConsentResolver resolver) {
        return compose(runtime, environment, speechEnvironment, resolver, MediaDevRequestLedger.inMemory());
    }

    static MediaDevGroundedAnswerRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                                 Map<String, String> speechEnvironment,
                                                 RightsConsentResolver resolver, MediaDevRequestLedger ledger) {
        var engine = MediaLocalVisionComposition.engineFrom(environment).orElse(null);
        if (engine == null) return null;
        LocalWhisperCppSttProvider stt = LocalWhisperCppSttProvider.fromEnvironment(speechEnvironment);
        Optional<DocumentIntelligenceSceneTextFactory.Binding> documentIntelligence = Optional.empty();
        if (ledger != null) {
            Optional<SceneTextRecognitionService.OperationIdentityReservation> reservation = ledger.durable()
                    ? Optional.of(ledger.sceneTextOperationIdentityReservation()) : Optional.empty();
            if (reservation.isPresent()) {
                documentIntelligence = ServiceLoader.load(DocumentIntelligenceSceneTextFactory.class).findFirst()
                        .flatMap(factory -> factory.compose(environment, runtime, reservation));
            }
        }
        MediaDevGroundedLocalChildren children = MediaDevGroundedLocalChildren.from(
                environment, engine, stt, documentIntelligence);
        if (children == null) return null;
        return new MediaDevGroundedAnswerRuntime(runtime, children, children, resolver, ledger);
    }
}
