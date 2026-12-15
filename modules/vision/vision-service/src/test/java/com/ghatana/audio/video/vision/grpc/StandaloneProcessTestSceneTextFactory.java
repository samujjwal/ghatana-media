package com.ghatana.audio.video.vision.grpc;

import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Test-only absent-client binding for proving standalone server lifecycle and fail-closed readiness. */
public final class StandaloneProcessTestSceneTextFactory implements DocumentIntelligenceSceneTextFactory {
    @Override
    public Optional<Binding> compose(
            Map<String, String> environment,
            MediaProcessingRuntimePort mediaRuntimePort,
            Optional<SceneTextRecognitionService.OperationIdentityReservation> operationIdentityReservation) {
        var source = new MediaRuntimeSceneTextSource(mediaRuntimePort);
        var policy = new SceneTextRecognitionService.Policy(
                "fixture-provider", "1", "fixture-model", "1", Set.of("image/png"), Set.of("en"),
                1_000, Map.of("maxLines", 1));
        var service = new SceneTextRecognitionService(Optional.empty(),
                check -> SceneTextRecognitionService.Decision.of(SceneTextRecognitionService.SourceStatus.UNAVAILABLE),
                policy);
        return Optional.of(new Binding(service, source));
    }
}
