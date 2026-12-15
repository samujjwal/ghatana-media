package com.ghatana.audio.video.vision.scenetext;

import com.ghatana.media.runtime.MediaProcessingRuntimePort;

import java.util.Map;
import java.util.Optional;

/** Optional source-free DI client composition for Media's existing scene-text service. */
public interface DocumentIntelligenceSceneTextFactory {
    Optional<Binding> compose(
            Map<String, String> environment,
            MediaProcessingRuntimePort mediaRuntimePort,
            Optional<SceneTextRecognitionService.OperationIdentityReservation> operationIdentityReservation);

    record Binding(SceneTextRecognitionService recognitionService,
                   MediaRuntimeSceneTextSource sourceResolver) {
        public Binding {
            java.util.Objects.requireNonNull(recognitionService, "recognitionService");
            java.util.Objects.requireNonNull(sourceResolver, "sourceResolver");
        }
    }
}
