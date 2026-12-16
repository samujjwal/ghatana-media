/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the replay gate without submitting or invoking a provider. */
class MediaToolReplayAuthorityTest {
    private static final String VERSION = "sha256:" + "a".repeat(64);
    private final AuthenticatedPrincipal actor = new AuthenticatedPrincipal("tenant", "user", Instant.now());

    private static final class Port implements MediaJobSubmissionPort {
        ProcessingJob job;
        boolean revoked;
        boolean consentRequired;
        boolean external;
        int submits;
        int checks;

        @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal actor) {
            submits++;
            throw new AssertionError("replay must not submit");
        }
        @Override public Optional<ProcessingJob> findByRequestId(AuthenticatedPrincipal actor, String id) {
            return Optional.ofNullable(job);
        }
        @Override public MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                AuthenticatedPrincipal actor, String source, ArtifactVersion version, JobType type, String purpose) {
            checks++;
            if (revoked) return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.REVOKED, null);
            Instant now = Instant.now();
            var boundary = external ? ProcessingBoundary.EXTERNAL : ProcessingBoundary.LOCAL;
            var evidence = new MediaSourceAuthorizationContracts.Evidence("authority", "decision", actor.tenantId(),
                    actor.principalId(), "owner", source, version, version.value().substring(7), type.name(), purpose,
                    "provider", "v1", boundary, "local", ProviderDataRetention.NONE,
                    Set.of(type.name().toLowerCase(java.util.Locale.ROOT)), Set.of("local"),
                    Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                    consentRequired ? MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING
                            : MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    consentRequired ? MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                            : MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    consentRequired ? "consent" : "", "clock", 0, now.minusSeconds(1), now.plusSeconds(60), "version-id");
            return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
        }
    }

    private static ToolExecutionEnvelope envelope(String tool, Map<String, Object> input) {
        return ToolExecutionEnvelope.of(tool, "1.0.0", "agent", null, "tenant", ToolActionClass.CALL_EXTERNAL, "1.0", input);
    }

    private static ToolContract contract(ToolExecutionEnvelope e) {
        return new ToolContract(e.toolId(), e.toolVersion(), "test", "test", e.actionClass(), false, true,
                Map.of(), Map.of(), Set.of(), ToolTransport.IN_PROCESS, null, Map.of());
    }

    private static ProcessingJob job(ToolExecutionEnvelope e, JobType type, String provider) {
        return new ProcessingJob("job", MediaToolJobBridge.requestIdFor(e.invocationId()), "tenant", "user", "source",
                type, provider, JobStatus.COMPLETED, Instant.now(), Instant.now(), Instant.now(), Map.of("present", true), "", 2,
                VERSION, "sha256:" + "b".repeat(64));
    }

    @Test void checksCurrentRightsForEachSupportedToolWithoutDispatch() throws Exception {
        var calls = Map.of(
                envelope(SpeechToTextToolHandler.TOOL_ID, Map.of("audioSource", Map.of("mediaArtifactId", "source"),
                        "sourceArtifactVersion", VERSION)), JobType.SPEECH_TO_TEXT,
                envelope(TextToSpeechToolHandler.TOOL_ID, Map.of("sourceArtifactId", "source",
                        "sourceArtifactVersion", VERSION, "text", "hello")), JobType.TEXT_TO_SPEECH,
                envelope(VisionAnalysisToolHandler.TOOL_ID, Map.of("mediaSource", Map.of("mediaArtifactId", "source"),
                        "sourceArtifactVersion", VERSION)), JobType.VISION);
        var port = new Port();
        var gate = new MediaToolJobBridge(port, "dev").replayRevalidator();
        for (var call : calls.entrySet()) {
            var e = call.getKey();
            port.job = job(e, call.getValue(), "provider");
            assertThat(gate.revalidate(e, contract(e), actor)).isEmpty();
            port.revoked = true;
            assertThat(gate.revalidate(e, contract(e), actor).orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
            port.revoked = false;
        }
        assertThat(port.checks).isEqualTo(6);
        assertThat(port.submits).isZero();
    }

    @Test void withholdsForConsentExternalWrongTenantAndDifferentProvider() throws Exception {
        var e = envelope(SpeechToTextToolHandler.TOOL_ID, Map.of("audioSource", Map.of("mediaArtifactId", "source"),
                "sourceArtifactVersion", VERSION));
        var port = new Port();
        port.job = job(e, JobType.SPEECH_TO_TEXT, "provider");
        var gate = new MediaToolJobBridge(port, "dev").replayRevalidator();
        port.consentRequired = true;
        assertThat(gate.revalidate(e, contract(e), actor).orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        port.consentRequired = false;
        port.external = true;
        assertThat(gate.revalidate(e, contract(e), actor).orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        port.external = false;
        port.job = job(e, JobType.SPEECH_TO_TEXT, "different");
        assertThat(gate.revalidate(e, contract(e), actor).orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(gate.revalidate(e, contract(e), new AuthenticatedPrincipal("other", "user", Instant.now()))
                .orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(port.submits).isZero();
    }
}
