package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalVisionEngine;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.sun.net.httpserver.HttpExchange;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MediaDevVisionReplayFenceTest {
    @Test
    void missingReplayNeverDispatchesOrRegistersEvenWithAdmittedSource() throws Exception {
        var runtime = mock(MediaRuntime.class);
        var engine = mock(LocalVisionEngine.class);
        var registrar = mock(MediaDevProjectRenderRuntime.OutputRegistrar.class);
        when(runtime.devAdmission()).thenReturn(new MediaDevRenderAdmission(new SimpleMeterRegistry(), 2, 1));
        var now = Instant.now();
        var source = new MediaArtifact("tenant", "principal", "source", "scene.png", "image/png", 12,
                "a".repeat(64), "local-object", "INTERNAL", now, now.plusSeconds(60), Map.of());
        when(runtime.artifact("tenant", "principal", "source")).thenReturn(Optional.of(source));
        var rights = new RightsConsentResolver() {
            @Override public String resolverId() { return "fixture-only"; }
            @Override public boolean ready() { return true; }
            @Override public Resolution resolve(com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest request) {
                assertThat(request.scope()).isEqualTo(Scope.PROCESSING);
                assertThat(request.artifactVersion()).isEqualTo(source.versionId());
                return new Resolution(Verdict.ADMITTED, Set.of(), List.of("fixture-attestation"), resolverId());
            }
        };
        var vision = new MediaDevVisionRuntime(runtime, engine, null, rights, registrar);
        var principal = new AuthenticatedPrincipal("tenant", "principal", now, AssuranceSource.DEV_ISSUED);
        var context = new MediaDevProjectRenderRuntime.RegistrationContext(principal, "workspace", "request", scope ->
                new MediaDevProjectRenderRuntime.RegistrationAuthority("tenant", "principal", "workspace", scope,
                        MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                        null, null, null, null));
        var request = new MediaDevVisionRuntime.AnalyzeRequest("request", "source", source.versionId(), Set.of("caption"), 0);

        for (boolean hasLedger : new boolean[] {false, true}) {
            if (hasLedger) vision.withLedger(MediaDevRequestLedger.inMemory());
            assertThatThrownBy(() -> vision.analyze(context, "tenant", "principal", request, true))
                    .isInstanceOfSatisfying(MediaDevRequestLedger.LedgerRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("REQUEST_REPLAY_UNAVAILABLE"));
        }
        var exchange = mock(HttpExchange.class);
        when(exchange.getAttribute(anyString())).thenReturn(Set.of("media:artifact:read", "media:artifact:create"));
        String body = "{\"requestId\":\"request\",\"artifactId\":\"source\",\"artifactVersionId\":\""
                + source.versionId() + "\",\"tasks\":[\"caption\"]}";
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        var response = mock(MediaDevCreativeOutputRoutes.Responder.class);
        var routes = new MediaDevVisionRoutes(vision, runtime, (ignored, tenant, actor, id, artifact, version) -> context);
        routes.handle(exchange, MediaDevVisionRoutes.ANALYSES + "/replay", "POST", "tenant", "principal", 4096, response);
        verify(response).error(eq(exchange), eq(503), eq("REQUEST_REPLAY_UNAVAILABLE"), anyString(), anyMap());
        verifyNoInteractions(engine, registrar);
    }
}
