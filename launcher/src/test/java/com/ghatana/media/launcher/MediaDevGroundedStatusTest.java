package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalModelAdmission;
import com.ghatana.audio.video.vision.local.LocalVisionEngine;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaDevGroundedStatusTest {
    @Test
    void statusKeepsConfiguredDocumentIntelligenceProjection() {
        var children = mock(MediaDevGroundedAnswerRuntime.Children.class);
        var rights = mock(RightsConsentResolver.class);
        var diStatus = Map.<String, Object>of("kind", "DOCUMENT_INTELLIGENCE", "status", "CONFIGURED",
                "binding", "CONFIGURED", "health", "NOT_CHECKED");
        when(children.status()).thenReturn(Map.of("documentIntelligence", diStatus));
        when(rights.resolverId()).thenReturn("fixture-resolver");
        when(rights.ready()).thenReturn(true);

        var grounded = new MediaDevGroundedAnswerRuntime(mock(MediaRuntime.class), mock(MediaDevGroundedAnswerRuntime.Probe.class),
                children, rights, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                MediaDevRequestLedger.inMemory());

        assertThat(grounded.status()).containsEntry("documentIntelligence", diStatus);
    }

    @Test
    void statusDefaultsToUnavailableWhenChildrenHaveNoDocumentIntelligenceProjection() {
        var children = mock(MediaDevGroundedAnswerRuntime.Children.class);
        var rights = mock(RightsConsentResolver.class);
        when(children.status()).thenReturn(Map.of());
        when(rights.resolverId()).thenReturn("fixture-resolver");
        when(rights.ready()).thenReturn(false);

        var grounded = new MediaDevGroundedAnswerRuntime(mock(MediaRuntime.class), mock(MediaDevGroundedAnswerRuntime.Probe.class),
                children, rights, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                MediaDevRequestLedger.inMemory());

        Map<?, ?> diStatus = (Map<?, ?>) grounded.status().get("documentIntelligence");
        assertThat(diStatus.get("status")).isEqualTo("UNAVAILABLE");
        assertThat(diStatus.get("binding")).isEqualTo("UNAVAILABLE");
    }

    @Test
    void localChildrenReportBindingStateWithoutClaimingHealthOrExposingConfiguration() {
        LocalVisionEngine vision = mock(LocalVisionEngine.class);
        var notAdmitted = new LocalModelAdmission.Admission(LocalModelAdmission.State.NOT_ADMITTED,
                LocalModelAdmission.NOT_ADMITTED_MANIFEST_MISSING, null);
        when(vision.florenceAdmission()).thenReturn(notAdmitted);
        when(vision.qwenAdmission()).thenReturn(notAdmitted);
        when(vision.sidecarHealthy()).thenReturn(false);

        String endpoint = "https://private-di.example.invalid";
        String tokenUrl = "https://identity.private.example.invalid/token";
        String secretFile = "/run/secrets/private-document-intelligence-client-secret";
        Map<String, String> environment = Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, "/usr/bin/ffmpeg",
                MediaDevProjectRenderRuntime.FFPROBE_ENV, "/usr/bin/ffprobe",
                "MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT", endpoint,
                "MEDIA_DOCUMENT_INTELLIGENCE_TOKEN_URL", tokenUrl,
                "MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE", secretFile);

        var unconfigured = MediaDevGroundedLocalChildren.from(environment, vision, null, Optional.empty());
        Map<?, ?> unavailable = (Map<?, ?>) unconfigured.status().get("documentIntelligence");
        assertThat(unavailable.get("status")).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.get("binding")).isEqualTo("UNAVAILABLE");

        var binding = new DocumentIntelligenceSceneTextFactory.Binding(
                mock(SceneTextRecognitionService.class), mock(MediaRuntimeSceneTextSource.class));
        var configured = MediaDevGroundedLocalChildren.from(environment, vision, null, Optional.of(binding));
        Map<String, Object> status = configured.status();
        Map<?, ?> configuredStatus = (Map<?, ?>) status.get("documentIntelligence");
        assertThat(configuredStatus.get("status")).isEqualTo("CONFIGURED");
        assertThat(configuredStatus.get("binding")).isEqualTo("CONFIGURED");
        assertThat(configuredStatus.get("health")).isEqualTo("NOT_CHECKED");
        assertThat(status.toString()).doesNotContain(endpoint, tokenUrl, secretFile,
                "/usr/bin/ffmpeg", "/usr/bin/ffprobe");
    }
}
