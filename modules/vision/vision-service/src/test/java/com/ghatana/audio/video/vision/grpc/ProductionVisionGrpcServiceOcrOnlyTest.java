package com.ghatana.audio.video.vision.grpc;

import com.ghatana.audio.video.common.observability.MediaProcessingMetrics;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** OCR_ONLY uses the installed source-free client factory and never composes a Media OCR transport. */
class ProductionVisionGrpcServiceOcrOnlyTest {

    private boolean ready = true;

    @Test
    void ocrOnlyBindsSceneTextWithoutDetectorAndKeepsDetectorRpcsUnavailable() {
        ProductionVisionGrpcService.Composition composition = ProductionVisionGrpcService.compose(
                environment(), new FakePort(), List.of(factory()));
        assertThat(composition.detector()).isNull();
        assertThat(composition.profile()).isNull();
        assertThat(composition.sceneText()).isNotNull();

        ProductionVisionGrpcService service = new ProductionVisionGrpcService(
                composition, MediaProcessingMetrics.create());
        try {
            assertThat(service.isProviderReady()).isTrue();
            assertThat(service.isInferenceProviderAdmitted()).isFalse();
        } finally {
            service.close();
        }
    }

    @Test
    void ocrOnlyReadinessTracksTheSupportedClientAdmissionProbe() {
        ProductionVisionGrpcService service = new ProductionVisionGrpcService(
                ProductionVisionGrpcService.compose(environment(), new FakePort(), List.of(factory())),
                MediaProcessingMetrics.create());
        try {
            assertThat(service.isProviderReady()).isTrue();
            ready = false;
            assertThat(service.isProviderReady()).isFalse();
        } finally {
            service.close();
        }
    }

    @Test
    void ocrOnlyFailsClosedWithoutRuntimePortOrSupportedClientBinding() {
        Map<String, String> environment = environment();
        assertThatThrownBy(() -> ProductionVisionGrpcService.compose(environment, null, List.of(factory())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("runtime port");
        assertThatThrownBy(() -> ProductionVisionGrpcService.compose(environment, new FakePort(), List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not installed");
    }

    @Test
    void mediaOwnedLegacyHttpEndpointIsNeverUsedAsFallback() {
        Map<String, String> environment = environment();
        environment.remove("MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT");
        environment.put("DI_ENDPOINT", "http://127.0.0.1:8765");
        assertThatThrownBy(() -> ProductionVisionGrpcService.compose(environment, new FakePort(), List.of(factory())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DI_ENDPOINT is unsupported");
    }

    @Test
    void unknownCapabilityProfileIsRejected() {
        Map<String, String> environment = environment();
        environment.put("VISION_CAPABILITY_PROFILE", "SOMETHING_ELSE");
        assertThatThrownBy(() -> ProductionVisionGrpcService.compose(environment, new FakePort(), List.of(factory())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VISION_CAPABILITY_PROFILE");
    }

    private Map<String, String> environment() {
        Map<String, String> environment = new HashMap<>();
        environment.put("VISION_CAPABILITY_PROFILE", "OCR_ONLY");
        environment.put("MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT", "https://shared-https:9444");
        return environment;
    }

    private DocumentIntelligenceSceneTextFactory factory() {
        SceneTextRecognitionService service = mock(SceneTextRecognitionService.class);
        when(service.providerCurrentlyAdmitted()).thenAnswer(ignored -> ready);
        return (environment, port, reservation) -> Optional.of(
                new DocumentIntelligenceSceneTextFactory.Binding(
                        service, new MediaRuntimeSceneTextSource(port)));
    }

    private static final class FakePort implements MediaProcessingRuntimePort {
        @Override public ProcessingJob submit(ProcessingJobRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override public Optional<ProcessingJob> job(String tenantId, String principalId, String jobId) {
            return Optional.empty();
        }

        @Override public Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId) {
            return Optional.empty();
        }

        @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                String tenantId, String principalId, String artifactId, ArtifactVersion sourceVersion,
                JobType jobType, String purpose, AuthenticatedPrincipal authenticated) {
            return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
    }
}
