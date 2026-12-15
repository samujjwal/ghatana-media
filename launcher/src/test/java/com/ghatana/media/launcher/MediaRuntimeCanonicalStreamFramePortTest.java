package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.audio.streaming.StreamFrameReconciler;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MediaRuntimeCanonicalStreamFramePortTest {

    @Test
    void canonicalStreamLeaseAndFrameUseConfiguredRuntimeClock() throws Exception {
        var root = Files.createTempDirectory("media-canonical-stream-runtime-clock-");
        var provider = new LocalStreamingProvider();
        Instant runtimeNow = Instant.now().minusSeconds(1);
        Clock runtimeClock = Clock.fixed(runtimeNow, ZoneOffset.UTC);
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(
                config,
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider),
                List.of(),
                null,
                null,
                runtimeClock);

        try {
            var registration = runtime.openStream(request(provider, "runtime-clock"));
            assertThat(registration.session().createdAt()).isEqualTo(runtimeNow);
            assertThat(registration.session().leaseExpiresAt()).isEqualTo(runtimeNow.plusSeconds(30));

            var connected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());
            assertThat(connected.leaseExpiresAt()).isEqualTo(runtimeNow.plusSeconds(30));
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", connected.sessionId(), registration.connectionToken());
            var binding = port.currentBinding("tenant-a", connected.sessionId(), "principal-a").orElseThrow();
            assertThat(port.offer(binding, frame(0)).acknowledgedSequence()).isZero();
            assertThat(runtime.stream("tenant-a", "principal-a", connected.sessionId()).orElseThrow().lastSequence())
                    .isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void streamOpenUsesAtomicNativeIntentWithoutDirectEventPlanePublication() throws Exception {
        var root = Files.createTempDirectory("media-canonical-stream-open-intent-");
        var provider = new LocalStreamingProvider();
        var backingStore = new LocalMediaRuntimeSupport.StreamStore();
        var intent = new AtomicReference<MediaLifecycleEventIntent>();
        var directPublications = new AtomicInteger();
        MediaStreamSessionStore streamStore = (MediaStreamSessionStore) Proxy.newProxyInstance(
                MediaStreamSessionStore.class.getClassLoader(),
                new Class<?>[] {MediaStreamSessionStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicStreamOpenedLifecycleEvent")) return true;
                    if (method.getName().equals("createWithLifecycleIntent")) {
                        intent.set((MediaLifecycleEventIntent) arguments[2]);
                        return backingStore.create(
                                (com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession) arguments[0],
                                (String) arguments[1]);
                    }
                    try {
                        return method.invoke(backingStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        MediaLifecycleEventPublisher publisher = new MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-event-plane"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(com.ghatana.media.runtime.MediaLifecycleEvent event) {
                directPublications.incrementAndGet();
            }
        };
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(
                config, new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), streamStore, null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), publisher,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider), List.of());

        try {
            var registration = runtime.openStream(request(provider, "correlation-open-intent"));

            assertThat(intent).hasValueSatisfying(event -> {
                assertThat(event.eventId()).isEqualTo(
                        "media:media.stream.opened:" + registration.session().sessionId() + ":1");
                assertThat(event.eventType()).isEqualTo("media.stream.opened");
                assertThat(event.eventVersion()).isEqualTo("1.0.0");
                assertThat(event.tenantId()).isEqualTo("tenant-a");
                assertThat(event.principalRef()).isEqualTo(registration.session().principalId());
                assertThat(event.correlationId()).isEqualTo("correlation-open-intent");
                assertThat(event.aggregateType()).isEqualTo("stream-session");
                assertThat(event.aggregateId()).isEqualTo(registration.session().sessionId());
                assertThat(event.aggregateVersion()).isEqualTo(1);
                assertThat(event.dataClassification()).isEqualTo("RESTRICTED");
                assertThat(event.payload()).containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                        "streamSessionId", registration.session().sessionId(),
                        "streamKind", "AUDIO",
                        "streamState", "OPEN"));
                assertThat(event.toPayload()).containsEntry("eventVersion", "1.0.0")
                        .containsEntry("dataClassification", "RESTRICTED")
                        .containsEntry("principalRef", registration.session().principalId());
            });
            assertThat(runtime.closeStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken()).state())
                    .isEqualTo(StreamState.CLOSED);
            assertThat(directPublications).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void lostProviderCloseResponsePersistsUnknownAndPreventsAnotherCloseDispatch() throws Exception {
        var root = Files.createTempDirectory("media-canonical-stream-close-unknown-");
        var provider = org.mockito.Mockito.spy(new LocalStreamingProvider());
        var receiverCloseCalls = new AtomicInteger();
        var lostResponse = new IllegalStateException("fixture lost provider close response after effect");
        org.mockito.Mockito.doAnswer(call -> {
            receiverCloseCalls.incrementAndGet();
            throw lostResponse;
        }).when(provider).closeSession(org.mockito.ArgumentMatchers.any());
        var streamStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.StreamStore());
        org.mockito.Mockito.doReturn(true).when(streamStore).supportsAtomicStreamClosedLifecycleEvent();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), new LocalMediaRuntimeSupport.JobStore(),
                streamStore, null, List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
        try {
            var registration = runtime.openStream(request(provider, "close-response-lost"));
            var session = registration.session();
            String token = registration.connectionToken();
            var connected = runtime.connectStream(session.tenantId(), session.sessionId(), token);
            assertThatThrownBy(() -> runtime.closeStream(session.tenantId(), session.principalId(), session.sessionId(), token))
                    .isInstanceOf(com.ghatana.media.runtime.MediaStreamOutcomeUnknownException.class)
                    .hasCause(lostResponse);
            var unknown = runtime.stream(session.tenantId(), session.principalId(), session.sessionId()).orElseThrow();
            assertThat(unknown.state()).isEqualTo(StreamState.FAILED);
            assertThat(unknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
            assertThat(unknown.lastSequence()).isEqualTo(connected.lastSequence());
            assertThat(runtime.closeStream(session.tenantId(), session.principalId(), session.sessionId(), token))
                    .isEqualTo(unknown);
            assertThat(receiverCloseCalls).hasValue(1);
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never())
                    .closeWithLifecycleIntent(org.mockito.ArgumentMatchers.any());
        } finally {
            runtime.close();
        }
    }

    @Test
    void framePayloadReachesLocalProviderExactlyAndResistsCallerAndProviderMutation() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-payload-");
        var expectedPayload = new byte[] {
            0x00, 0x7f, (byte) 0x80, (byte) 0xff, 0x11, 0x22, 0x33, 0x44,
            0x55, 0x66, 0x77, (byte) 0x88, (byte) 0x99, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc, 0x0d
        };
        var callerPayload = expectedPayload.clone();
        var decodedFrame = new AudioStreamSession.DecodedFrame(0, 12_345L, callerPayload);
        var provider = new MutatingStreamingProvider(expectedPayload);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-payload"));
            assertThat(registration.session().sourceRef()).isNull();
            assertThat(registration.session().sequenceStart()).isZero();
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            callerPayload[0] = 0x5a;
            var result = port.offer(binding, decodedFrame);

            assertThat(result).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
            assertThat(provider.calls()).isEqualTo(1);
            assertThat(provider.receivedPayload()).containsExactly(expectedPayload);
            assertThat(provider.payloadAfterMutationAttempt()).containsExactly(expectedPayload);
            assertThat(decodedFrame.payload()).containsExactly(expectedPayload);
            String scrape = runtime.prometheusMetrics();
            assertThat(scrape).contains(
                    "media_capture_frames_total{contract_version=\"v1\",kind=\"audio\",outcome=\"success\",service=\"launcher\"} 1.0");
            assertThat(scrape).doesNotContain("session_id", "source_id", "tenant_id", "provider_id");
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalSessionBindsExactSourceAndSequenceAcrossFramesReconnectAndTransition() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-source-binding-");
        var provider = new LocalStreamingProvider();
        var backingStreamStore = new LocalMediaRuntimeSupport.StreamStore();
        var workspaceAtOpen = new AtomicReference<String>();
        MediaStreamSessionStore streamStore = (MediaStreamSessionStore) Proxy.newProxyInstance(
                MediaStreamSessionStore.class.getClassLoader(),
                new Class<?>[] {MediaStreamSessionStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicStreamOpenedLifecycleEvent")) return true;
                    if (method.getName().equals("createWithLifecycleIntent") && arguments.length == 4) {
                        workspaceAtOpen.set((String) arguments[3]);
                        return backingStreamStore.create(
                                (com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession) arguments[0],
                                (String) arguments[1]);
                    }
                    try {
                        return method.invoke(backingStreamStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore, null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
        String sourceRef = "capture://camera-7/stream@v4";
        try {
            var legacyRequest = request(provider, "canonical-source-binding");
            var canonicalRequest = new CanonicalStreamSessionOpenRequest(
                    new StreamSessionRequest(legacyRequest.tenantId(), legacyRequest.principalId(),
                            legacyRequest.correlationId(), legacyRequest.streamKind(), legacyRequest.providerHint(),
                            legacyRequest.maximumBufferedBytes(), legacyRequest.leaseDuration(), legacyRequest.metadata(),
                            legacyRequest.governanceContext(), "camera-clock-v3"),
                    sourceRef, 7);
            var authenticated = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());
            var registration = runtime.openCanonicalStreamSession(canonicalRequest, authenticated, "workspace-canonical");

            assertThat(workspaceAtOpen).hasValue("workspace-canonical");
            assertThat(registration.session().sourceRef()).isEqualTo(sourceRef);
            assertThat(registration.session().sequenceStart()).isEqualTo(7);
            assertThat(registration.session().lastSequence()).isEqualTo(6);
            assertThat(registration.session().sourceVersion()).isNull();
            assertThat(registration.session().sourceCursor()).isNull();
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            assertThat(binding.lastAcknowledgedSequence()).isEqualTo(6);
            assertThat(binding.sourceRef()).isEqualTo(sourceRef);
            assertThat(binding.sequenceStart()).isEqualTo(7);
            assertThat(binding.clockDomainRef()).isEqualTo("camera-clock-v3");
            assertThat(port.offer(binding, new AudioStreamSession.DecodedFrame(6, 120L, new byte[] {1}))
                    .disposition()).isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isZero();

            var accepted = port.offerWithFeedback(binding,
                    new AudioStreamSession.DecodedFrame(7, 140L, new byte[] {2}, "artifact-source@v9", 37L));
            assertThat(accepted.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(7));
            var afterFrame = runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow();
            assertThat(afterFrame.lastSequence()).isEqualTo(7);
            assertThat(afterFrame.sourceRef()).isEqualTo(sourceRef);
            assertThat(afterFrame.sequenceStart()).isEqualTo(7);
            assertThat(afterFrame.sourceVersion()).isEqualTo("artifact-source@v9");
            assertThat(afterFrame.sourceCursor()).isEqualTo(37L);
            var transitioned = streamStore.transition(afterFrame, StreamState.DEGRADED);
            assertThat(transitioned.sourceRef()).isEqualTo(sourceRef);
            assertThat(transitioned.sequenceStart()).isEqualTo(7);

            var reconnected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());
            assertThat(reconnected.sourceRef()).isEqualTo(sourceRef);
            assertThat(reconnected.sequenceStart()).isEqualTo(7);
            assertThat(reconnected.lastSequence()).isEqualTo(7);
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalSessionWithoutHostRetainedWorkspaceFailsBeforeSessionCreation() throws Exception {
        var root = Files.createTempDirectory("media-canonical-stream-workspace-required-");
        var provider = new LocalStreamingProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), streamStore, null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
        try {
            var baseRequest = request(provider, "canonical-workspace-required");
            var request = new CanonicalStreamSessionOpenRequest(
                    new StreamSessionRequest(baseRequest.tenantId(), baseRequest.principalId(),
                            baseRequest.correlationId(), baseRequest.streamKind(), baseRequest.providerHint(),
                            baseRequest.maximumBufferedBytes(), baseRequest.leaseDuration(), baseRequest.metadata(),
                            baseRequest.governanceContext(), "camera-clock-workspace-required"),
                    "capture://camera-7/stream@v4", 0);
            var authenticated = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());

            assertThatThrownBy(() -> runtime.openCanonicalStreamSession(request, authenticated))
                    .isInstanceOfSatisfying(
                            com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class,
                            failure -> assertThat(failure.modality()).isEqualTo("WORKSPACE_CONTEXT"));
            assertThat(streamStore.sessionCount()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalSessionRequestValidatesSequenceAndOpaqueReferenceBoundsWithoutNormalizing() {
        var provider = new LocalStreamingProvider();
        var legacyRequest = request(provider, "canonical-source-bounds");
        var requestWithClock = new StreamSessionRequest(legacyRequest.tenantId(), legacyRequest.principalId(),
                legacyRequest.correlationId(), legacyRequest.streamKind(), legacyRequest.providerHint(),
                legacyRequest.maximumBufferedBytes(), legacyRequest.leaseDuration(), legacyRequest.metadata(),
                legacyRequest.governanceContext(), "camera-clock-v3");
        String exactRef = "source:camera-7@v4";
        assertThat(new CanonicalStreamSessionOpenRequest(requestWithClock, exactRef, 0).sourceRef())
                .isEqualTo(exactRef);
        assertThat(new CanonicalStreamSessionOpenRequest(requestWithClock, exactRef, 9_007_199_254_740_991L)
                .sequenceStart()).isEqualTo(9_007_199_254_740_991L);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, exactRef, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, exactRef,
                9_007_199_254_740_992L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, " source@v4", 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, "source@v4" + (char) 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, "x".repeat(385), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalStreamSessionOpenRequest(requestWithClock, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void frameAckUsesCanonicalStoreAndRejectsStaleOrDuplicateBinding() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-");
        var provider = new LocalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-a"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            assertThat(port).isInstanceOf(CanonicalStreamFramePort.class);
            assertThat(runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), "wrong-token")
                    .currentBinding("tenant-a", registration.session().sessionId(), "principal-a"))
                    .isEmpty();

            var firstBinding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            assertThat(firstBinding.purposeRef()).isEqualTo("media.stream.audio.capture");
            var identity = new StreamFrameReconciler.SessionIdentity(
                    firstBinding.streamId(), firstBinding.tenantId(), firstBinding.principalId(),
                    firstBinding.purposeRef(), firstBinding.sessionRevision());
            var reconciler = StreamFrameReconciler.open(identity);
            assertThat(reconciler.offer(frame(1))).isEqualTo(StreamFrameReconciler.Disposition.HELD);
            assertThat(provider.calls()).isZero();
            assertThat(reconciler.offer(frame(0))).isEqualTo(StreamFrameReconciler.Disposition.DELIVERED);
            assertThat(port.offer(firstBinding, frame(0)))
                    .isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
            assertThat(reconciler.nextAck()).isZero();

            var released = reconciler.takeDelivered();
            assertThat(released.sequenceNumber()).isEqualTo(1);
            var secondBinding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            assertThat(port.offer(secondBinding, released))
                    .isEqualTo(CanonicalStreamFramePort.Result.acknowledged(1));
            assertThat(runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow()
                    .lastSequence()).isEqualTo(1);

            assertThat(port.offer(firstBinding, frame(2)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(2);

            var duplicateBinding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            assertThat(port.offer(duplicateBinding, frame(1)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(2);

            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            assertThat(port.offer(duplicateBinding, frame(2)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(2);
        } finally {
            runtime.close();
        }
    }

    @Test
    void audioSequenceGapHasNoProviderOrDurableAckEffect() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-sequence-gap-");
        var provider = new LocalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "audio-sequence-gap"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var initial = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            assertThat(port.offer(initial, frame(0))).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));

            var next = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            var beforeGap = runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow();
            assertThat(port.offer(next, frame(2)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(1);
            assertThat(runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow())
                    .isEqualTo(beforeGap);

            assertThat(port.offer(next, frame(1))).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(1));
            assertThat(provider.calls()).isEqualTo(2);
        } finally {
            runtime.close();
        }
    }

    @Test
    void sourceCheckpointCommitsWithAckAndMismatchOrMissingPositionStopsBeforeProvider() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-source-checkpoint-");
        var provider = new LocalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "source-checkpoint"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            var first = port.offerWithFeedback(binding,
                    new AudioStreamSession.DecodedFrame(0, 987_654L, new byte[] {1}, "source@v7", 10L));

            assertThat(first.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
            var stored = runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow();
            assertThat(stored.lastSequence()).isZero();
            assertThat(stored.sourceVersion()).isEqualTo("source@v7");
            assertThat(stored.sourceCursor()).isEqualTo(10L);
            var nextBinding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            var changedVersion = port.offerWithFeedback(nextBinding,
                    new AudioStreamSession.DecodedFrame(1, 987_655L, new byte[] {2}, "source@v8", 11L));
            assertThat(changedVersion.result().disposition()).isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            var missingPosition = port.offerWithFeedback(nextBinding,
                    new AudioStreamSession.DecodedFrame(1, 987_655L, new byte[] {2}));
            assertThat(missingPosition.result().disposition()).isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(1);
            assertThat(runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.lastSequence()).isZero();
                        assertThat(current.sourceVersion()).isEqualTo("source@v7");
                        assertThat(current.sourceCursor()).isEqualTo(10L);
                    });

            var second = port.offerWithFeedback(nextBinding,
                    new AudioStreamSession.DecodedFrame(1, 987_656L, new byte[] {3}, "source@v7", 11L));
            assertThat(second.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(1));
            var advanced = runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow();
            assertThat(advanced.lastSequence()).isEqualTo(1);
            assertThat(advanced.sourceVersion()).isEqualTo("source@v7");
            assertThat(advanced.sourceCursor()).isEqualTo(11L);
            assertThat(provider.calls()).isEqualTo(2);
        } finally {
            runtime.close();
        }
    }

    @Test
    void sourceBoundMultimodalFirstFrameRequiresCheckpointBeforeProviderDispatch() throws Exception {
        var root = Files.createTempDirectory("media-canonical-multimodal-source-position-required-");
        var provider = new MultimodalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));

        try {
            var request = new StreamSessionRequest(
                    "tenant-a", "principal-a", "multimodal-source-position", StreamKind.MULTIMODAL,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of(),
                    new MediaGovernanceContext(
                            "consent-a", "media.stream.multimodal.capture", "local", Set.of("local"), false, false),
                    "capture-clock-v1");
            var canonicalRequest = new CanonicalStreamSessionOpenRequest(
                    request, "capture://camera-7/stream@v4", 0);
            var authenticated = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());
            var registration = runtime.openCanonicalStreamSession(
                    canonicalRequest, authenticated, "workspace-canonical");
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var audioPort = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = audioPort.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            var missingPosition = audioPort.offerWithFeedback(
                    binding, new AudioStreamSession.DecodedFrame(0, 120L, new byte[] {1}));

            assertThat(missingPosition.result().disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isZero();
            assertThat(runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.lastSequence()).isEqualTo(-1);
                        assertThat(current.sourceVersion()).isNull();
                        assertThat(current.sourceCursor()).isNull();
                        assertThat(current.inFlightSequence()).isNull();
                    });

            var accepted = audioPort.offerWithFeedback(binding,
                    new AudioStreamSession.DecodedFrame(0, 120L, new byte[] {2}, "capture@v4", 0L));
            assertThat(accepted.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void frameAckRequiresExactCanonicalStoreReadbackAndCannotBeRetriedBlindly() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-readback-");
        var provider = new LocalStreamingProvider();
        var backingStore = new LocalMediaRuntimeSupport.StreamStore();
        var hideCommittedReadback = new AtomicBoolean();
        MediaStreamSessionStore streamStore = (MediaStreamSessionStore) Proxy.newProxyInstance(
                MediaStreamSessionStore.class.getClassLoader(),
                new Class<?>[] {MediaStreamSessionStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("find") && hideCommittedReadback.get()) {
                        return java.util.Optional.empty();
                    }
                    try {
                        Object result = method.invoke(backingStore, arguments);
                        if (method.getName().equals("recordFrame")) hideCommittedReadback.set(true);
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-readback"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void unconfirmedFrameReservationNeverDispatchesProvider() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-reservation-");
        var provider = new LocalStreamingProvider();
        var backingStore = new LocalMediaRuntimeSupport.StreamStore();
        MediaStreamSessionStore streamStore = (MediaStreamSessionStore) Proxy.newProxyInstance(
                MediaStreamSessionStore.class.getClassLoader(),
                new Class<?>[] {MediaStreamSessionStore.class},
                (proxy, method, arguments) -> {
                    try {
                        Object result = method.invoke(backingStore, arguments);
                        return method.getName().equals("beginFrame") ? arguments[0] : result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-readback"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
            assertThat(provider.calls()).isZero();
            var persisted = runtime.stream("tenant-a", "principal-a", registration.session().sessionId()).orElseThrow();
            assertThat(persisted.lastSequence()).isEqualTo(-1L);
            assertThat(persisted.inFlightSequence()).isEqualTo(0L);
        } finally {
            runtime.close();
        }
    }

    @Test
    void concurrentAudioSessionsKeepIndependentAckCursorsAt1_16And64Clients() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-concurrent-");
        var provider = new LocalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var executor = Executors.newFixedThreadPool(64);

        try {
            for (int clientCount : List.of(1, 16, 64)) {
                var bindings = new ArrayList<CanonicalStreamFramePort.Binding>(clientCount);
                var ports = new ArrayList<CanonicalStreamFramePort>(clientCount);
                var streamIds = new ArrayList<String>(clientCount);
                for (int i = 0; i < clientCount; i++) {
                    var registration = runtime.openStream(request(
                            provider, "correlation-audio-" + clientCount + "-" + i));
                    runtime.connectStream(
                            "tenant-a", registration.session().sessionId(), registration.connectionToken());
                    var port = runtime.audioStreamFramePort(
                            "tenant-a", "principal-a", registration.session().sessionId(),
                            registration.connectionToken());
                    ports.add(port);
                    streamIds.add(registration.session().sessionId());
                    bindings.add(port.currentBinding("tenant-a", registration.session().sessionId(),
                            "principal-a").orElseThrow());
                }

                int callsBefore = provider.calls();
                var results = new ArrayList<java.util.concurrent.Future<CanonicalStreamFramePort.Result>>(
                        clientCount);
                for (int i = 0; i < clientCount; i++) {
                    final int client = i;
                    results.add(executor.submit(() -> ports.get(client).offer(bindings.get(client), frame(0))));
                }
                for (var result : results) {
                    assertThat(result.get(5, TimeUnit.SECONDS))
                            .isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
                }
                assertThat(provider.calls()).isEqualTo(callsBefore + clientCount);
                for (String streamId : streamIds) {
                    assertThat(runtime.stream("tenant-a", streamId).orElseThrow())
                            .satisfies(session -> {
                                assertThat(session.lastSequence()).isZero();
                                assertThat(session.inFlightSequence()).isNull();
                                assertThat(session.finality()).isEqualTo(StreamFinality.NONE);
                            });
                }
            }
        } finally {
            executor.shutdownNow();
            runtime.close();
        }
    }

    @Test
    void unresolvedProviderOutcomeNeverBecomesAckOrReplay() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-unknown-");
        var provider = new BlockingStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofMillis(50), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-a"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
            assertThat(port.offer(binding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
            assertThat(provider.calls()).isEqualTo(1);
            assertThat(runtime.prometheusMetrics())
                    .contains("media_capture_frames_total{contract_version=\"v1\",kind=\"audio\",outcome=\"unknown\",service=\"launcher\"}");
        } finally {
            runtime.close();
        }
    }

    @Test
    void synchronousProviderFailuresRecordOneUnknownFrameMetricAndAreNotReplayed() throws Exception {
        for (boolean returnNull : List.of(false, true)) {
            var root = Files.createTempDirectory("media-canonical-audio-stream-sync-failure-");
            var provider = new SynchronousFailureStreamingProvider(returnNull);
            var runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(2), 1, "", "", true, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root),
                    new LocalMediaRuntimeSupport.JobStore(),
                    new LocalMediaRuntimeSupport.StreamStore(),
                    null,
                    List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                    List.of(provider));

            try {
                var registration = runtime.openStream(request(provider, "correlation-sync-failure"));
                runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
                var port = runtime.audioStreamFramePort(
                        "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
                var binding = port.currentBinding(
                        "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

                assertThat(port.offer(binding, frame(0)).disposition())
                        .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
                assertThat(port.offer(binding, frame(0)).disposition())
                        .isEqualTo(CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN);
                assertThat(provider.calls()).isEqualTo(1);
                assertThat(runtime.prometheusMetrics())
                        .contains("media_capture_frames_total{contract_version=\"v1\",kind=\"audio\",outcome=\"unknown\",service=\"launcher\"} 1.0");
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void canonicalAudioEosUsesNextCursorAndPreservesBackpressureFeedback() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-eos-");
        var provider = new FeedbackStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(request(provider, "correlation-audio-eos"));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var binding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();

            var frameFeedback = port.offerWithFeedback(binding, frame(0));

            assertThat(frameFeedback.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(0));
            assertThat(frameFeedback.feedbackAvailable()).isTrue();
            assertThat(frameFeedback.bufferedBytes()).isEqualTo(48);
            assertThat(frameFeedback.backpressured()).isTrue();

            var eosBinding = port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a").orElseThrow();
            var eosFeedback = port.endOfStreamWithFeedback(eosBinding);

            assertThat(eosFeedback.result()).isEqualTo(CanonicalStreamFramePort.Result.acknowledged(1));
            assertThat(eosFeedback.feedbackAvailable()).isTrue();
            assertThat(eosFeedback.backpressured()).isTrue();
            assertThat(provider.lastFrameWasEndOfStream()).isTrue();
            assertThat(runtime.stream("tenant-a", registration.session().sessionId()).orElseThrow())
                    .satisfies(session -> {
                        assertThat(session.state()).isEqualTo(StreamState.DRAINING);
                        assertThat(session.finality()).isEqualTo(StreamFinality.NONE);
                        assertThat(session.lastSequence()).isEqualTo(1);
                        assertThat(session.inFlightSequence()).isNull();
                    });
            assertThat(port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a")).isEmpty();
            assertThat(provider.calls()).isEqualTo(2);
        } finally {
            runtime.close();
        }
    }

    @Test
    void expiredCanonicalAudioLeaseCannotDispatchAFrame() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-expired-");
        var provider = new LocalStreamingProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        String connectionToken = "expired-audio-connection-token";
        Instant now = Instant.now();
        Instant expiredAt = now.minusSeconds(1);
        String sessionId = "expired-audio-session";
        var expiredSession = new com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession(
                "tenant-a", sessionId, "principal-a", StreamKind.AUDIO,
                provider.providerId(), StreamState.CONNECTED,
                -1, 0, 512, 1, expiredAt, now.minusSeconds(60), now.minusSeconds(2), null,
                java.util.Map.of("governance.purpose", "media.stream.audio.capture"), 1);
        streamStore.create(expiredSession, tokenHash(connectionToken));
        var persistedBefore = runtime.stream("tenant-a", "principal-a", sessionId).orElseThrow();

        try {
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", sessionId, connectionToken);
            assertThat(port.currentBinding("tenant-a", sessionId, "principal-a")).isEmpty();
            var staleBinding = new CanonicalStreamFramePort.Binding(
                    sessionId, "tenant-a", "principal-a", "media.stream.audio.capture",
                    1, 1, -1, expiredAt);

            assertThat(port.offer(staleBinding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.LEASE_EXPIRED);
            assertThat(provider.calls()).isZero();
            assertThat(runtime.stream("tenant-a", "principal-a", sessionId).orElseThrow())
                    .satisfies(current -> {
                        assertThat(current.version()).isEqualTo(persistedBefore.version());
                        assertThat(current.lastSequence()).isEqualTo(persistedBefore.lastSequence());
                        assertThat(current.inFlightSequence()).isEqualTo(persistedBefore.inFlightSequence());
                        assertThat(current.inFlightAttemptId()).isEqualTo(persistedBefore.inFlightAttemptId());
                        assertThat(current.bufferedBytes()).isEqualTo(persistedBefore.bufferedBytes());
                    });
        } finally {
            runtime.close();
        }
    }

    @Test
    void placeholderPurposeDoesNotProduceAFrameBinding() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-purpose-");
        var provider = new LocalStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-a", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of()));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());

            assertThat(port.currentBinding(
                    "tenant-a", registration.session().sessionId(), "principal-a"))
                    .isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void audioPortRejectsCanonicalVideoSessionKind() throws Exception {
        var root = Files.createTempDirectory("media-canonical-audio-stream-kind-");
        var provider = new VideoOnlyStreamingProvider();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-video", StreamKind.VIDEO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of(),
                    new MediaGovernanceContext(
                            "consent-a", "media.stream.video.capture", "local", Set.of("local"), false, false)));
            runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
            var port = runtime.audioStreamFramePort(
                    "tenant-a", "principal-a", registration.session().sessionId(), registration.connectionToken());
            var session = runtime.stream("tenant-a", "principal-a", registration.session().sessionId())
                    .orElseThrow();
            var forgedAudioBinding = new CanonicalStreamFramePort.Binding(
                    session.sessionId(), session.tenantId(), session.principalId(),
                    "media.stream.video.capture", session.reconnectCount(), session.version(),
                    session.lastSequence(), session.leaseExpiresAt());

            assertThat(port.currentBinding("tenant-a", session.sessionId(), "principal-a")).isEmpty();
            assertThat(port.offer(forgedAudioBinding, frame(0)).disposition())
                    .isEqualTo(CanonicalStreamFramePort.Disposition.NOT_ADMITTED);
            assertThat(provider.calls()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void multimodalSessionDoesNotFallBackToAudioOrVideoOnlyProviders() throws Exception {
        var root = Files.createTempDirectory("media-canonical-multimodal-provider-selection-");
        var audioProvider = new LocalStreamingProvider();
        var videoProvider = new VideoOnlyStreamingProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(audioProvider, videoProvider));
        try {
            var multimodalRequest = new StreamSessionRequest(
                    "tenant-a", "principal-a", "multimodal-no-fallback", StreamKind.MULTIMODAL,
                    "", 128, Duration.ofSeconds(30), java.util.Map.of(),
                    new MediaGovernanceContext(
                            "consent-a", "media.stream.multimodal.capture", "local", Set.of("local"), false, false));

            assertThatThrownBy(() -> runtime.openStream(multimodalRequest))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No Media streaming provider available for MULTIMODAL");
            assertThat(streamStore.sessionCount()).isZero();
        } finally {
            runtime.close();
        }
    }

    private static AudioStreamSession.DecodedFrame frame(int sequence) {
        return new AudioStreamSession.DecodedFrame(sequence, sequence * 20L, new byte[] {1, 2, 3});
    }

    private static String tokenHash(String token) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static StreamSessionRequest request(MediaStreamingProvider provider, String correlationId) {
        return new StreamSessionRequest(
                "tenant-a", "principal-a", correlationId, StreamKind.AUDIO,
                provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of(),
                new MediaGovernanceContext(
                        "consent-a", "media.stream.audio.capture", "local", Set.of("local"), false, false));
    }

    private static final class LocalStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "local-audio-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        int calls() { return calls.get(); }
    }

    private static final class BlockingStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "blocking-local-audio-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            return new CompletableFuture<>();
        }

        int calls() { return calls.get(); }
    }

    private static final class SynchronousFailureStreamingProvider implements MediaStreamingProvider {
        private final boolean returnNull;
        private final AtomicInteger calls = new AtomicInteger();

        private SynchronousFailureStreamingProvider(boolean returnNull) {
            this.returnNull = returnNull;
        }

        @Override public String providerId() { return "synchronous-failure-audio-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            if (returnNull) return null;
            throw new IllegalStateException("synthetic synchronous provider failure");
        }

        int calls() { return calls.get(); }
    }

    private static final class FeedbackStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<Boolean> lastEndOfStream = new AtomicReference<>(false);

        @Override public String providerId() { return "feedback-local-audio-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            lastEndOfStream.set(frame.endOfStream());
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), frame.endOfStream() ? 0 : 48, true));
        }

        int calls() { return calls.get(); }
        boolean lastFrameWasEndOfStream() { return lastEndOfStream.get(); }
    }

    private static final class MutatingStreamingProvider implements MediaStreamingProvider {
        private final byte[] expectedPayload;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<byte[]> receivedPayload = new AtomicReference<>();
        private final AtomicReference<byte[]> payloadAfterMutationAttempt = new AtomicReference<>();

        private MutatingStreamingProvider(byte[] expectedPayload) {
            this.expectedPayload = expectedPayload.clone();
        }

        @Override public String providerId() { return "mutating-local-audio-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            byte[] providerView = frame.payload();
            receivedPayload.set(providerView.clone());
            providerView[0] ^= (byte) 0xff;
            byte[] afterMutationAttempt = frame.payload();
            payloadAfterMutationAttempt.set(afterMutationAttempt.clone());
            if (!java.util.Arrays.equals(expectedPayload, afterMutationAttempt)) {
                return CompletableFuture.failedFuture(
                        new AssertionError("provider mutation changed the original stream frame payload"));
            }
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), afterMutationAttempt.length, false));
        }

        int calls() { return calls.get(); }
        byte[] receivedPayload() { return receivedPayload.get().clone(); }
        byte[] payloadAfterMutationAttempt() { return payloadAfterMutationAttempt.get().clone(); }
    }

    private static final class VideoOnlyStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "local-video-only-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.VIDEO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        int calls() { return calls.get(); }
    }

    private static final class MultimodalStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "local-multimodal-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.MULTIMODAL); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        int calls() { return calls.get(); }
    }
}
