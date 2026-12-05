package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.video.streaming.CanonicalVideoStreamFramePort;
import com.ghatana.video.streaming.VideoStreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk;
import com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaConsentAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Behavioral proof that consent is refreshed before every external frame and reconnect. */
class MediaConsentRevocationTest {

    @Test
    void canonicalExternalStreamCannotOpenWithoutSourceRightsAdmission() throws Exception {
        var root = Files.createTempDirectory("media-canonical-stream-source-rights-");
        var authority = new MutableConsentAuthority();
        var provider = new RecordingExternalProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(
                        true, "local", 8093, 1_024, 64, 1_024, Duration.ofSeconds(2), 1,
                        "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                authority,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var governance = new MediaGovernanceContext(
                "consent-1",
                "speech-transcription",
                DataClassification.CONFIDENTIAL,
                "us",
                Set.of("us-west-2"),
                true,
                "short-lived-media",
                false,
                false,
                "",
                BiometricSensitivity.NONE,
                AutomationRisk.ASSISTIVE);
        var sessionRequest = new StreamSessionRequest(
                "tenant-a", "principal-a", "correlation-canonical-source-rights", StreamKind.AUDIO,
                provider.providerId(), 128, Duration.ofSeconds(30), Map.of(), governance, "clock-test-v1");
        var canonicalRequest = new CanonicalStreamSessionOpenRequest(
                sessionRequest, "source:test-stream@v1", 0);

        try {
            assertThatThrownBy(() -> runtime.openCanonicalStreamSession(
                    canonicalRequest,
                    new AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now()), "workspace-a"))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> {
                        var denied = (MediaCapabilityNotAdmittedException) failure;
                        assertThat(denied.reason())
                                .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED);
                        assertThat(denied.modality()).isEqualTo("STREAM_SOURCE_RIGHTS");
                    });
            assertThat(authority.verifications()).isEqualTo(1);
            assertThat(streamStore.sessionCount()).isZero();
            assertThat(provider.acceptedFrames()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void revocationStopsNewFramesAndReconnectButStillAllowsResourceTermination() throws Exception {
        var root = Files.createTempDirectory("media-consent-revocation-");
        var authority = new MutableConsentAuthority();
        var provider = new RecordingExternalProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(
                        true, "local", 8093, 1_024, 64, 1_024, Duration.ofSeconds(2), 1,
                        "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                authority,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        MediaGovernanceContext governance = new MediaGovernanceContext(
                "consent-1",
                "speech-transcription",
                DataClassification.CONFIDENTIAL,
                "us",
                Set.of("us-west-2"),
                true,
                "short-lived-media",
                false,
                false,
                "",
                BiometricSensitivity.NONE,
                AutomationRisk.ASSISTIVE);
        try {
            var registration = new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-a", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), Map.of(), governance);
            var verifiedThenDenied = assertThatThrownBy(() -> runtime.openStream(registration))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .actual();
            assertThat(((MediaCapabilityNotAdmittedException) verifiedThenDenied).reason())
                    .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED);
            assertThat(authority.verifications())
                    .as("unauthenticated external streams are denied before reading consent")
                    .isZero();
            assertThat(streamStore.sessionCount()).isZero();
            assertThat(provider.acceptedFrames()).isZero();

            // Simulate durable external sessions created by an older runtime. The source-rights
            // gate must run before reconnect mutation and before frame reservation/provider work.
            String token = "legacy-session-token";
            String connectedToken = "legacy-connected-session-token";
            Instant now = Instant.now();
            String id = "legacy-external-session";
            String connectedId = "legacy-connected-external-session";
            var metadata = Map.<String, Object>of(
                    "governance.consentId", governance.consentId(),
                    "governance.purpose", governance.purpose(),
                    "governance.classification", governance.classification().name(),
                    "governance.residency", governance.residency(),
                    "governance.allowedRegions", List.of("us-west-2"),
                    "governance.externalProcessingAllowed", true,
                    "governance.retentionPolicy", governance.retentionPolicy());
            streamStore.create(new StreamSession("tenant-a", id, "principal-a", StreamKind.AUDIO,
                    provider.providerId(), StreamState.OPEN, -1, 0, 128, 0,
                    now.plusSeconds(30), now, now, null, metadata, 1),
                    tokenHash(token));
            streamStore.create(new StreamSession("tenant-a", connectedId, "principal-a", StreamKind.AUDIO,
                    provider.providerId(), StreamState.CONNECTED, -1, 0, 128, 1,
                    now.plusSeconds(30), now, now, null, metadata, 1),
                    tokenHash(connectedToken));
            CanonicalStreamFramePort audioPort = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", connectedId, connectedToken);
            var audioBinding = audioPort.currentBinding("tenant-a", connectedId, "principal-a").orElseThrow();
            var audioFrame = new AudioStreamSession.DecodedFrame(0, 0L, new byte[] {1, 2, 3});

            var openBeforeReconnect = runtime.stream("tenant-a", id).orElseThrow();
            assertThatThrownBy(() -> runtime.connectStream("tenant-a", id, token))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED));
            assertThat(runtime.stream("tenant-a", id).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(openBeforeReconnect.version());
                        assertThat(current.state()).isEqualTo(StreamState.OPEN);
                        assertThat(current.reconnectCount()).isZero();
                    });

            var connectedBeforeFrame = runtime.stream("tenant-a", connectedId).orElseThrow();
            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connectedId, connectedToken, 0,
                    "must-not-leave".getBytes(StandardCharsets.UTF_8), false, Instant.now())))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED));
            assertThat(runtime.stream("tenant-a", connectedId).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(connectedBeforeFrame.version());
                        assertThat(current.state()).isEqualTo(StreamState.CONNECTED);
                        assertThat(current.lastSequence()).isEqualTo(-1);
                        assertThat(current.inFlightSequence()).isNull();
                    });
            assertThat(provider.acceptedFrames()).isZero();
            assertThat(authority.verifications()).isEqualTo(3);

            // This legacy connected session lets the test isolate the consent refresh seam. New
            // external sessions remain NOT_ADMITTED by the source-rights gate above.
            authority.expire();
            var connectedBeforeExpiredReconnect = runtime.stream("tenant-a", connectedId).orElseThrow();
            assertThatThrownBy(() -> runtime.connectStream("tenant-a", connectedId, connectedToken))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
            assertThat(runtime.stream("tenant-a", connectedId).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(connectedBeforeExpiredReconnect.version());
                        assertThat(current.reconnectCount())
                                .isEqualTo(connectedBeforeExpiredReconnect.reconnectCount());
                        assertThat(current.state()).isEqualTo(StreamState.CONNECTED);
                    });

            var connectedBeforeExpiredFrame = runtime.stream("tenant-a", connectedId).orElseThrow();
            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connectedId, connectedToken, 0,
                    "expired-consent-frame".getBytes(StandardCharsets.UTF_8), false, Instant.now())))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
            assertThat(runtime.stream("tenant-a", connectedId).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(connectedBeforeExpiredFrame.version());
                        assertThat(current.lastSequence()).isEqualTo(-1);
                        assertThat(current.inFlightSequence()).isNull();
                    });
            assertThat(audioPort.offer(audioBinding, audioFrame).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.acceptedFrames()).isZero();
            assertThat(authority.verifications()).isEqualTo(6);

            authority.revoke();
            assertThatThrownBy(() -> runtime.connectStream(
                    "tenant-a", id, token))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
            var connectedBeforeRevokedFrame = runtime.stream("tenant-a", connectedId).orElseThrow();
            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connectedId, connectedToken, 0,
                    "revoked-consent-frame".getBytes(StandardCharsets.UTF_8), false, Instant.now())))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
            assertThat(runtime.stream("tenant-a", connectedId).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(connectedBeforeRevokedFrame.version());
                        assertThat(current.lastSequence()).isEqualTo(-1);
                        assertThat(current.inFlightSequence()).isNull();
                    });
            assertThat(audioPort.offer(audioBinding, audioFrame).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.acceptedFrames()).isZero();
            assertThat(provider.closed()).isFalse();
            assertThat(runtime.stream("tenant-a", id).orElseThrow().state()).isEqualTo(StreamState.OPEN);
            assertThat(authority.verifications()).isEqualTo(9);

            var closed = runtime.closeStream("tenant-a", connectedId, connectedToken);
            assertThat(closed.state()).isEqualTo(StreamState.CLOSED);
            assertThat(provider.closed()).isTrue();
            assertThat(provider.terminationUsedCancellation()).isTrue();
            assertThat(provider.terminationUsedVerifiedConsent()).isTrue();
            assertThat(authority.verifications())
                    .as("resource termination reuses prior evidence and performs no new disclosure")
                    .isEqualTo(9);
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalVideoFramePortRechecksConsentBeforeDispatch() throws Exception {
        var root = Files.createTempDirectory("media-video-consent-revocation-");
        var authority = new MutableConsentAuthority();
        var provider = new RecordingExternalProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(
                        true, "local", 8093, 1_024, 64, 1_024, Duration.ofSeconds(2), 1,
                        "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                authority,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        String token = "legacy-connected-video-session-token";
        Instant now = Instant.now();
        String purpose = "media.stream.video.capture";
        Map<String, Object> metadata = Map.ofEntries(
                Map.entry("governance.consentId", "video-consent-1"),
                Map.entry("governance.purpose", purpose),
                Map.entry("governance.classification", DataClassification.CONFIDENTIAL.name()),
                Map.entry("governance.residency", "us"),
                Map.entry("governance.allowedRegions", List.of("us-west-2")),
                Map.entry("governance.externalProcessingAllowed", true),
                Map.entry("governance.retentionPolicy", "short-lived-media"),
                Map.entry("governance.providerRetentionAllowed", false),
                Map.entry("governance.biometricAllowed", false),
                Map.entry("governance.biometricBasis", ""),
                Map.entry("governance.biometricSensitivity", BiometricSensitivity.NONE.name()),
                Map.entry("governance.automationRisk", AutomationRisk.ASSISTIVE.name()));
        var connected = new StreamSession(
                "tenant-video", "legacy-video-session", "principal-video", StreamKind.VIDEO,
                provider.providerId(), StreamState.CONNECTED, -1, 0, 128, 1,
                now.plusSeconds(30), now.minusSeconds(60), now.minusSeconds(30), null, metadata, 1);
        streamStore.create(connected, tokenHash(token));

        try {
            CanonicalVideoStreamFramePort port = runtime.videoStreamFramePort(
                    "tenant-video", "principal-video", connected.sessionId(), token);
            var binding = port.currentBinding(
                    "tenant-video", connected.sessionId(), "principal-video").orElseThrow();
            authority.revoke();

            assertThat(port.offer(binding, new VideoStreamSession.DecodedFrame(
                    0, true, 12L, new byte[] {1, 2, 3})).disposition())
                    .isEqualTo(CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.acceptedFrames()).isZero();
            assertThat(runtime.stream("tenant-video", "principal-video", connected.sessionId()).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(connected.version());
                        assertThat(current.lastSequence()).isEqualTo(-1);
                        assertThat(current.inFlightSequence()).isNull();
                    });
            assertThat(authority.verifications()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    private static final class MutableConsentAuthority implements MediaConsentAuthority {
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean expired = new AtomicBoolean();
        private final AtomicInteger verifications = new AtomicInteger();

        @Override public String authorityId() { return "mutable-consent-authority"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }

        @Override
        public ConsentDecision verify(
                String tenantId,
                String principalId,
                MediaGovernanceContext governance,
                String operation) {
            verifications.incrementAndGet();
            if (!active.get()) return ConsentDecision.unverified();
            Instant now = Instant.now();
            return new ConsentDecision(
                    true,
                    authorityId(),
                    governance.consentId(),
                    expired.get() ? now.minusSeconds(10) : now,
                    expired.get() ? now.minusSeconds(1) : now.plusSeconds(60),
                    Set.of(governance.purpose()),
                    Set.of("us-west-2"),
                    true,
                    false);
        }

        void revoke() { active.set(false); }
        void expire() { expired.set(true); }
        int verifications() { return verifications.get(); }
    }

    private static String tokenHash(String token) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class RecordingExternalProvider implements MediaStreamingProvider {
        private final AtomicInteger frames = new AtomicInteger();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean terminationCancelled = new AtomicBoolean();
        private final AtomicBoolean terminationConsentVerified = new AtomicBoolean();

        @Override public String providerId() { return "external-stream-test"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO, StreamKind.VIDEO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
        @Override public String processingRegion() { return "us-west-2"; }
        @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            if (!context.consentDecision().activeAt(Instant.now())) {
                return CompletableFuture.failedFuture(new SecurityException("active consent required"));
            }
            frames.incrementAndGet();
            return CompletableFuture.completedFuture(new StreamAck(
                    frame.sequence(), context.session().bufferedBytes() + frame.payload().length, false));
        }

        @Override
        public void closeSession(StreamContext context) {
            closed.set(true);
            terminationCancelled.set(context.cancellation().cancelled());
            terminationConsentVerified.set(context.consentDecision().verified());
        }

        int acceptedFrames() { return frames.get(); }
        boolean closed() { return closed.get(); }
        boolean terminationUsedCancellation() { return terminationCancelled.get(); }
        boolean terminationUsedVerifiedConsent() { return terminationConsentVerified.get(); }
    }
}
