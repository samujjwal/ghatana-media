package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import io.grpc.StatusRuntimeException;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MediaRuntimeGrpcAudioSourceCaptureTest {

    @Test
    void configuredCaptureOpensAtTheExactIndexedSequenceStart() {
        var env = Map.of("MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_REF", "capture://device-7/session@v4",
                "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_VERSION", "artifact-audio@v9",
                "MEDIA_CAPTURE_GRPC_AUDIO_CLOCK_EPOCH", "device-clock-v2",
                "MEDIA_CAPTURE_GRPC_AUDIO_SEQUENCE_START", "8");
        var source = MediaGrpcCapture.Source.read(env, "AUDIO_");
        var capture = new MediaGrpcCapture(null, source, null, null, 128, 128);
        var request = new StreamSessionRequest("tenant", "principal", "correlation", StreamKind.AUDIO,
                "", 1024, Duration.ofMinutes(1), Map.of());
        var opened = capture.openRequest(request);
        assertThat(opened.sequenceStart()).isEqualTo(8);
        assertThat(opened.sourceRef()).isEqualTo(source.ref());
        assertThat(opened.sessionRequest().clockDomainRef()).isEqualTo(source.clock());
        assertThat(MediaGrpcCapture.sequenceStart(Map.of(), "VIDEO_")).isZero();
        for (String invalid : List.of("", "-1", "01", "2147483647", "not-a-number")) {
            assertThatThrownBy(() -> MediaGrpcCapture.sequenceStart(
                    Map.of("MEDIA_CAPTURE_GRPC_AUDIO_SEQUENCE_START", invalid), "AUDIO_"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(MediaGrpcCapture.sequenceStart(
                Map.of("MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START", "2147483646"), "VIDEO_")).isEqualTo(2147483646L);
    }

    @Test
    void audioPullFrameLimitIsBoundedByTheProtocolMaximum() {
        assertThat(MediaGrpcCapture.audioBatchFrames(Map.of())).isEqualTo(128);
        assertThat(MediaGrpcCapture.audioBatchFrames(Map.of("MEDIA_CAPTURE_GRPC_BATCH_FRAMES", "2"))).isEqualTo(2);
        assertThat(MediaGrpcCapture.audioBatchFrames(Map.of("MEDIA_CAPTURE_GRPC_BATCH_FRAMES", "128"))).isEqualTo(128);
        for (String invalid : List.of("0", "-1", "129", "not-a-number", "")) {
            assertThatThrownBy(() -> MediaGrpcCapture.audioBatchFrames(
                    Map.of("MEDIA_CAPTURE_GRPC_BATCH_FRAMES", invalid))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void captureUsesCurrentCanonicalSessionTupleAndPersistsAuthorizedCheckpoint() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-capture-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(false);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());

            var result = runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source);

            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
            assertThat(result.acknowledgedFrames()).isEqualTo(1);
            assertThat(source.request).isNotNull();
            assertThat(source.request.get().streamId()).isEqualTo(registration.session().sessionId());
            assertThat(source.request.get().sourceRef()).isEqualTo("capture://device-7/session@v4");
            assertThat(source.request.get().sourceVersion()).isEqualTo("artifact-audio@v9");
            assertThat(source.request.get().sequenceStart()).isEqualTo(8);
            assertThat(source.request.get().clockDomainRef()).isEqualTo("device-clock-v2");

            var persisted = runtime.stream("tenant-capture", "principal-capture", registration.session().sessionId())
                    .orElseThrow();
            assertThat(persisted.lastSequence()).isEqualTo(8);
            assertThat(persisted.sourceRef()).isEqualTo("capture://device-7/session@v4");
            assertThat(persisted.sequenceStart()).isEqualTo(8);
            assertThat(persisted.clockDomainRef()).isEqualTo("device-clock-v2");
            assertThat(persisted.sourceVersion()).isEqualTo("artifact-audio@v9");
            assertThat(persisted.sourceCursor()).isEqualTo(0L);
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void mismatchedSourceClockReadbackStopsBeforeFetchingOrOfferingAudio() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-clock-mismatch-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(true);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());
            var result = runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source);

            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
            assertThat(source.readbacks()).isEqualTo(1);
            assertThat(source.batches()).isZero();
            assertThat(provider.calls()).isZero();
            var unchanged = runtime.stream(
                    "tenant-capture", "principal-capture", registration.session().sessionId()).orElseThrow();
            assertThat(unchanged.lastSequence()).isEqualTo(7);
            assertThat(unchanged.sourceVersion()).isNull();
            assertThat(unchanged.sourceCursor()).isNull();
        } finally {
            runtime.close();
        }
    }

    @Test
    void bindRejectsCallerVersionThatContradictsPersistedSourceCheckpoint() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-version-mismatch-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(false);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());
            assertThat(runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source).disposition())
                    .isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);

            assertThatThrownBy(() -> runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v10", source))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("canonical Media checkpoint");
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void sourceRevokedDuringProviderCallLeavesUnknownReservationAndPreventsReplay() throws Exception {
        var provider = new LocalAudioProvider();
        var source = new AuthorizedSource(false);
        provider.onAccept = () -> source.revoked = true;
        try (var runtime = runtime(Files.createTempDirectory("capture-revoke-"), provider)) {
            var registration = openCanonical(runtime, provider);
            String session = registration.session().sessionId();
            runtime.connectStream("tenant-capture", session, registration.connectionToken());
            var result = runtime.captureAudioSource("tenant-capture", "principal-capture", session,
                    registration.connectionToken(), "artifact-audio@v9", source);
            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
            var stored = runtime.stream("tenant-capture", "principal-capture", session).orElseThrow();
            assertThat(stored.lastSequence()).isEqualTo(7);
            assertThat(stored.sourceCursor()).isNull();
            assertThatThrownBy(() -> runtime.captureAudioSource("tenant-capture", "principal-capture", session,
                    registration.connectionToken(), "artifact-audio@v9", source))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(provider.calls()).isEqualTo(1);
        }
    }

    @Test
    void peerGrantCannotReadBytesAfterCanonicalConsentWithdrawal(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        var authority = new MediaRuntimeContracts.MediaConsentAuthority() {
            public String authorityId() { return "test-consent"; }
            public boolean ready() { return true; }
            public boolean productionEligible() { return false; }
            public MediaRuntimeContracts.ConsentDecision verify(String tenant, String principal,
                    MediaGovernanceContext governance, String operation) {
                if (!active.get()) return MediaRuntimeContracts.ConsentDecision.unverified();
                var now = Instant.now();
                return new MediaRuntimeContracts.ConsentDecision(true, authorityId(), governance.consentId(),
                        now, now.plusSeconds(60), Set.of(governance.purpose()), Set.of("local"), false, false);
            }
        };
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider, authority)) {
            var opened = openCanonical(runtime, provider);
            String id = opened.session().sessionId();
            runtime.connectStream("tenant-capture", id, opened.connectionToken());
            var scope = scope(id, Scope.Kind.AUDIO);
            byte[] data = {1, 2};
            var source = new CaptureGrpcProvider.Source(scope, 17, Files.write(dir.resolve("source.pcm"), data),
                    List.of(segment(0, data, null)), true);
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, request) ->
                            new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source));
            try (var client = connect(dir, server.getPort(), "client")) {
                var reader = client.audio(scope.getWorkspace());
                var request = new GrpcAudioSourceCapture.Request("tenant-capture", id, "principal-capture",
                        scope.getPurpose(), "v1", scope.getSource(), 8, scope.getClockEpoch());
                var position = reader.readback(request, -1, 8);
                assertThat(position.sourceCursor()).isEqualTo(17);
                active.set(false);
                assertThatThrownBy(() -> reader.readBatch(request, position, 1, 2))
                        .isInstanceOf(StatusRuntimeException.class);
                assertThat(reader.readback(request, -1, 8).authorization())
                        .isEqualTo(GrpcAudioSourceCapture.Authorization.DENIED);
                assertThat(provider.calls()).isZero();
            } finally {
                server.shutdownNow();
            }
        }
    }

    @Test
    void indexedPeerUsesExactRegisteredSourceAndRechecksRightsOnResume(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        var consent = new MediaRuntimeContracts.MediaConsentAuthority() {
            public String authorityId() { return "test-consent"; }
            public boolean ready() { return true; }
            public boolean productionEligible() { return false; }
            public MediaRuntimeContracts.ConsentDecision verify(String tenant, String principal,
                    MediaGovernanceContext governance, String operation) {
                var now = Instant.now();
                return new MediaRuntimeContracts.ConsentDecision(true, authorityId(), governance.consentId(),
                        now, now.plusSeconds(60), Set.of(governance.purpose()), Set.of("local"), false, false);
            }
        };
        var rights = org.mockito.Mockito.mock(com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver.class);
        org.mockito.Mockito.when(rights.resolve(org.mockito.ArgumentMatchers.any())).thenAnswer(call ->
                new com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution(
                        active.get() ? com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict.ADMITTED
                                : com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict.REVOKED,
                        Set.of(), active.get() ? List.of("test-license") : List.of(), "test-rights"));
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider, consent)) {
            int sampleFrames = GrpcAudioSourceCapture.MAX_BATCH_FRAMES + 1;
            byte[] data = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(48_000, 2, new short[sampleFrames * 2]));
            String digest = MediaDevProjectRenderRuntime.sha256Hex(data);
            String clock = MediaDevSourceClockEvidence.clockId(digest, sampleFrames);
            String clockRef = "sha256:" + "a".repeat(64);
            var metadata = Map.<String, Object>of("masterSchema", MediaDevMasterRuntime.SCHEMA_MASTER,
                    "kind", MediaDevMasterRuntime.KIND_WAV, "scope", "DEV_ONLY", "sourceClockId", clock,
                    "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", sampleFrames,
                    "sourceClockEvidenceRef", clockRef, "sourceClockMappingEvidenceRef", clockRef);
            var upload = runtime.beginUpload(new MediaRuntimeContracts.UploadRequest("tenant-capture", "principal-capture",
                    "source.wav", "audio/wav", data.length, digest, "INTERNAL", Duration.ofHours(1), metadata),
                    "capture-source-upload");
            runtime.appendChunk("tenant-capture", "principal-capture", upload.uploadId(), 0, data);
            var artifact = runtime.completeUpload("tenant-capture", "principal-capture", upload.uploadId());
            String purpose = "media.stream.audio.capture";
            String pin = MediaDevProjectRenderRuntime.sha256Hex(artifact.versionId().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var request = new StreamSessionRequest("tenant-capture", "principal-capture", "indexed-capture", StreamKind.AUDIO,
                    provider.providerId(), 1024, Duration.ofSeconds(30), Map.of("capture.grpc.versionDigest", pin),
                    new MediaGovernanceContext("consent-capture", purpose, "local", Set.of("local"), false, false), clock);
            var opened = runtime.openCanonicalStreamSession(new CanonicalStreamSessionOpenRequest(request, artifact.artifactId(), 0),
                    new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-capture", "principal-capture", Instant.now()), "workspace-capture");
            String id = opened.session().sessionId();
            runtime.connectStream("tenant-capture", id, opened.connectionToken());
            Path source = Files.write(dir.resolve("source.wav"), data);
            var cert = java.security.cert.CertificateFactory.getInstance("X.509");
            String peerPin;
            try (var in = Files.newInputStream(dir.resolve("client.pem"))) {
                peerPin = MediaDevProjectRenderRuntime.sha256Hex(cert.generateCertificate(in).getEncoded());
            }
            String frames = java.util.stream.IntStream.range(0, sampleFrames).mapToObj(i -> {
                int offset = 44 + i * 4;
                String frameDigest = MediaDevProjectRenderRuntime.sha256Hex(java.util.Arrays.copyOfRange(data, offset, offset + 4));
                return "{\"offset\":" + offset + ",\"length\":4,\"sha256\":\"" + frameDigest
                        + "\",\"transportMillis\":" + (i * 1000L / 48_000) + "}";
            }).collect(java.util.stream.Collectors.joining(","));
            Path index = Files.writeString(dir.resolve("index.json"), """
                    {"schemaVersion":"media.capture.source-index.v1","sources":[{
                      "peerSha256":"%s","tenant":"tenant-capture","principal":"principal-capture",
                      "workspace":"workspace-capture","session":"%s","purpose":"%s","source":"%s",
                      "version":"%s","clockEpoch":"%s","kind":"AUDIO","sequenceStart":0,"firstCursor":17,
                      "file":"%s","fileSha256":"%s","sealed":true,
                      "frames":[%s]}]}
                    """.formatted(peerPin, id, purpose, artifact.artifactId(), artifact.versionId(), clock, source, digest, frames));
            var sourceRights = org.mockito.Mockito.mock(com.ghatana.media.runtime.MediaSourceRightsAdministration.class);
            org.mockito.Mockito.when(sourceRights.ready()).thenReturn(true);
            org.mockito.Mockito.when(sourceRights.record("tenant-capture", artifact.artifactId(), artifact.versionId()))
                    .thenReturn(java.util.Optional.of(MediaCaptureSourceIndexTest.nonhumanRecord("tenant-capture",
                            artifact.artifactId(), artifact.versionId(), digest, "principal-capture", "workspace-capture",
                            purpose, clockRef, null)));
            var authority = MediaCaptureSourceIndex.load(index, MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(index)),
                    runtime, rights, sourceRights);
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, authority);
            try (var client = connect(dir, server.getPort(), "client")) {
                var result = client.captureAudio(runtime, "tenant-capture", "principal-capture", id,
                        opened.connectionToken(), artifact.versionId());
                assertThat(result.acknowledgedFrames()).isEqualTo(GrpcAudioSourceCapture.MAX_BATCH_FRAMES);
                var stored = runtime.stream("tenant-capture", "principal-capture", id).orElseThrow();
                assertThat(stored.sourceVersion()).isEqualTo(artifact.versionId());
                assertThat(stored.sourceCursor()).isEqualTo(17 + GrpcAudioSourceCapture.MAX_BATCH_FRAMES - 1L);
                active.set(false);
                var retry = client.captureAudio(runtime, "tenant-capture", "principal-capture", id,
                        opened.connectionToken(), artifact.versionId());
                assertThat(retry.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.REVOKED);
                assertThat(provider.calls()).isEqualTo(GrpcAudioSourceCapture.MAX_BATCH_FRAMES);
                org.mockito.Mockito.verify(rights, org.mockito.Mockito.atLeastOnce()).resolve(
                        org.mockito.ArgumentMatchers.argThat(r -> r.tenantId().equals("tenant-capture")
                                && r.artifactId().equals(artifact.artifactId()) && r.artifactVersion().equals(artifact.versionId())
                                && r.contentSha256().equals(digest) && r.purpose().equals(purpose)));
            } finally { server.shutdownNow(); }
        }
    }

    @Test
    void changedPendingFrameAndUnsealedEosCannotCommitAcknowledgements(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        for (boolean changeAtEos : List.of(false, true)) {
            var provider = new LocalAudioProvider();
            try (var runtime = runtime(dir, provider)) {
                var opened = openCanonical(runtime, provider);
                String id = opened.session().sessionId();
                runtime.connectStream("tenant-capture", id, opened.connectionToken());
                var scope = scope(id, Scope.Kind.AUDIO);
                byte[] data = {1, 2};
                Path file = Files.write(dir.resolve("source.pcm"), data);
                var segment = segment(0, data, null);
                var sealed = new CaptureGrpcProvider.Source(scope, 17, file, List.of(segment), true);
                var changed = changeAtEos
                        ? new CaptureGrpcProvider.Source(scope, 17, file, List.of(segment), false)
                        : new CaptureGrpcProvider.Source(scope, 17, file, List.of(segment(0, new byte[]{9, 2}, null)), true);
                var access = new AtomicReference<>(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, sealed));
                var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                        dir.resolve("server.key"), runtime, (peer, request) -> access.get());
                try {
                    provider.onAccept = () -> {
                        if (provider.calls() == (changeAtEos ? 2 : 1)) {
                            access.set(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, changed));
                        }
                    };
                    runtime.configureGrpcCapture(captureEnvironment(dir, server.getPort(), scope));
                    var result = runtime.captureAudioSource("tenant-capture", "principal-capture", id, opened.connectionToken());
                    assertThat(result.disposition()).as(result.toString()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
                    var current = runtime.stream("tenant-capture", id).orElseThrow();
                    assertThat(current.lastSequence()).isEqualTo(changeAtEos ? 8 : 7);
                    assertThat(current.inFlightSequence()).isEqualTo(changeAtEos ? 9L : 8L);
                    assertThat(provider.calls()).isEqualTo(changeAtEos ? 2 : 1);
                } finally { server.shutdownNow(); }
            }
        }
    }

    @Test
    void liveAppendPreservesBatchBoundaryAndRejectsPrefixRollbackOrReconnect(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider)) {
            var registration = openCanonical(runtime, provider);
            String id = registration.session().sessionId();
            runtime.connectStream("tenant-capture", id, registration.connectionToken());
            var scope = scope(id, Scope.Kind.AUDIO);
            var file = Files.write(dir.resolve("source.pcm"), new byte[]{1, 2, 3, 4});
            var first = segment(0, new byte[]{1, 2}, null);
            var second = segment(2, new byte[]{3, 4}, null);
            var prefix = new CaptureGrpcProvider.Source(scope, 17, file, List.of(first), false);
            var sealed = new CaptureGrpcProvider.Source(scope, 17, file, List.of(first, second), true);
            var replaced = new CaptureGrpcProvider.Source(scope, 17, file, List.of(second), false);
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            var refresh = new AtomicReference<java.util.function.IntFunction<CaptureGrpcProvider.Source>>(n -> prefix);
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, request) -> new CaptureGrpcProvider.Access(
                            Decision.Status.AUTHORIZED, refresh.get().apply(reads.incrementAndGet())));
            try (var client = connect(dir, server.getPort(), "client")) {
                var reader = client.audio(scope.getWorkspace());
                var request = new GrpcAudioSourceCapture.Request("tenant-capture", id, "principal-capture",
                        scope.getPurpose(), "v1", scope.getSource(), 8, scope.getClockEpoch());
                var position = reader.readback(request, -1, 8);
                reads.set(0);
                refresh.set(n -> n == 1 ? prefix : sealed);
                var batch = reader.readBatch(request, position, 2, 4);
                assertThat(batch.frames()).singleElement().satisfies(f -> assertThat(f.payload()).containsExactly(1, 2));
                assertThat(batch.endOfStream()).isFalse();
                reads.set(0);
                refresh.set(n -> n == 2 ? sealed : prefix);
                assertThatThrownBy(() -> reader.readBatch(request, position, 2, 4))
                        .isInstanceOf(StatusRuntimeException.class);
                reads.set(0);
                refresh.set(n -> n == 1 ? prefix : replaced);
                assertThatThrownBy(() -> reader.readBatch(request, position, 2, 4))
                        .isInstanceOf(StatusRuntimeException.class);
                reads.set(0);
                refresh.set(n -> {
                    if (n == 2) runtime.connectStream("tenant-capture", id, registration.connectionToken());
                    return prefix;
                });
                assertThatThrownBy(() -> reader.readBatch(request, position, 2, 4))
                        .isInstanceOf(StatusRuntimeException.class);
                assertThat(provider.calls()).isZero();
                assertThat(runtime.stream("tenant-capture", id).orElseThrow().sourceCursor()).isNull();
                refresh.set(n -> sealed);
                var result = client.captureAudio(runtime, scope.getTenant(), scope.getPrincipal(), id,
                        registration.connectionToken(), scope.getVersion());
                assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.EOS);
                assertThat(provider.calls()).isEqualTo(3);
                assertThat(provider.payloads.get(0)).containsExactly(1, 2);
                assertThat(provider.payloads.get(1)).containsExactly(3, 4);
            } finally {
                server.shutdownNow();
            }
        }
    }

    @Test
    void mutualTlsSourceReplaysOnlyUncommittedBytesAndResumesAfterBackpressure(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider)) {
            var registration = openCanonical(runtime, provider);
            String session = registration.session().sessionId();
            String token = registration.connectionToken();
            runtime.connectStream("tenant-capture", session, token);
            var scope = scope(session, Scope.Kind.AUDIO);
            var file = Files.write(dir.resolve("source.pcm"), new byte[] {1, 2, 3, 4});
            var source = new CaptureGrpcProvider.Source(scope, 17, file, List.of(
                    segment(0, new byte[] {1, 2}, null), segment(2, new byte[] {3, 4}, null)), true);
            var access = new AtomicReference<>(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source));
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, requested) -> {
                        assertThat(peer.getSubjectX500Principal().getName()).isEqualTo("CN=client");
                        return access.get();
                    });
            var request = new GrpcAudioSourceCapture.Request("tenant-capture", session, "principal-capture",
                    scope.getPurpose(), "v1", scope.getSource(), 8, scope.getClockEpoch());
            try (var client = connect(dir, server.getPort(), "client");
                 var stranger = connect(dir, server.getPort(), "untrusted")) {
                assertThatThrownBy(() -> stranger.audio(scope.getWorkspace()).readback(request, -1, 8))
                        .isInstanceOf(StatusRuntimeException.class);
                assertThat(client.audio("wrong-workspace").readback(request, -1, 8).authorization())
                        .isEqualTo(GrpcAudioSourceCapture.Authorization.DENIED);
                var reader = client.audio(scope.getWorkspace());
                var initial = reader.readback(request, -1, 8);
                assertThat(initial.sourceCursor()).isEqualTo(17);
                assertThat(reader.readBatch(request, initial, 2, 2).frames()).singleElement()
                        .satisfies(f -> assertThat(f.payload()).containsExactly(1, 2));
                assertThat(reader.readback(request, 17, 8)).isEqualTo(initial);
                assertThat(reader.readback(request, 18, 9).authorization())
                        .isEqualTo(GrpcAudioSourceCapture.Authorization.DENIED);
                provider.backpressure = true;
                var env = captureEnvironment(dir, server.getPort(), scope);
                runtime.configureGrpcCapture(env);
                env.clear(); // The live host cannot be redirected by a later configuration mutation.
                assertThatThrownBy(() -> runtime.captureAudioSource(
                        "tenant-capture", "principal-capture", session, "wrong-token"))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(provider.calls()).isZero();
                var first = runtime.captureAudioSource("tenant-capture", "principal-capture", session, token);
                assertThat(first.disposition()).as(first.toString()).isEqualTo(GrpcAudioSourceCapture.Disposition.BACKPRESSURED);
                assertThat(provider.calls()).isEqualTo(1);
                assertThat(reader.readback(request, 17, 8).authorization())
                        .isEqualTo(GrpcAudioSourceCapture.Authorization.DENIED);
                runtime.connectStream("tenant-capture", session, token);
                try (var resumed = connect(dir, server.getPort(), "client")) {
                    var current = resumed.audio(scope.getWorkspace()).readback(request, 18, 9);
                    assertThat(current.sourceCursor()).isEqualTo(18);
                    // A peer must not silently replace a prior committed sample while retaining
                    // the same source version, next cursor and valid next payload.
                    var changed = new CaptureGrpcProvider.Source(scope, 17, file, List.of(
                            segment(0, new byte[]{9, 2}, null), source.frames().getLast()), true);
                    access.set(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, changed));
                    assertThatThrownBy(() -> reader.readBatch(request, current, 1, 2))
                            .isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("FAILED_PRECONDITION");
                    assertThat(provider.calls()).isOne();
                    access.set(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source));
                    Files.write(file, new byte[]{1, 2, 0, 4});
                    assertThatThrownBy(() -> reader.readBatch(request, current, 1, 2))
                            .isInstanceOf(StatusRuntimeException.class);
                    Files.write(file, new byte[]{1, 2, 3, 4});
                    provider.backpressure = false;
                    var last = runtime.captureAudioSource("tenant-capture", "principal-capture", session, token);
                    assertThat(last.disposition()).as(last.toString()).isEqualTo(GrpcAudioSourceCapture.Disposition.EOS);
                    assertThat(provider.calls()).isEqualTo(3);
                    assertThat(provider.payloads.get(0)).containsExactly(1, 2);
                    assertThat(provider.payloads.get(1)).containsExactly(3, 4);
                    assertThat(provider.payloads.get(2)).isEmpty();
                }
            } finally {
                server.shutdownNow();
            }
        }
    }

    @Test
    void providerDeliversNativeVideoPtsAndRechecksAuthorityAtCommit(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider)) {
            var registration = openCanonical(runtime, provider, StreamKind.VIDEO);
            String session = registration.session().sessionId();
            String token = registration.connectionToken();
            runtime.connectStream("tenant-capture", session, token);
            var scope = scope(session, Scope.Kind.VIDEO);
            var image = new java.awt.image.BufferedImage(16, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
            Path file = dir.resolve("frame.jpg");
            assertThat(javax.imageio.ImageIO.write(image, "jpeg", file.toFile())).isTrue();
            byte[] payload = Files.readAllBytes(file);
            var timing = VideoTiming.newBuilder().setTicks(3003).setNumerator(1).setDenominator(90000)
                    .setKeyFrame(true).build();
            Files.write(file, payload, java.nio.file.StandardOpenOption.APPEND);
            var source = new CaptureGrpcProvider.Source(scope, 42, file, List.of(segment(0, payload, timing),
                    segment(payload.length, payload, timing.toBuilder().setTicks(6006).build())), false);
            var access = new AtomicReference<>(new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source));
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, requested) -> access.get());
            try (var client = connect(dir, server.getPort(), "client")) {
                var reader = client.video(scope.getWorkspace());
                var request = new GrpcVideoSourceCapture.Request("tenant-capture", session, "principal-capture",
                        scope.getPurpose(), "v1", scope.getSource(), 8, scope.getClockEpoch());
                var start = reader.readback(request, -1, 8);
                var frame = reader.readBatch(request, start, 1, payload.length).frames().getFirst();
                assertThat(frame.presentationPts().ticks()).isEqualTo(3003);
                assertThat(frame.presentationPts().timebaseDenominator()).isEqualTo(90000);
                assertThat(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(frame.payload())).getWidth())
                        .isEqualTo(16);
                provider.onAccept = () -> {
                    if (provider.calls() == 2) access.set(new CaptureGrpcProvider.Access(Decision.Status.REVOKED, null));
                };
                runtime.configureGrpcCapture(captureEnvironment(dir, server.getPort(), scope));
                var result = runtime.captureVideoSource("tenant-capture", "principal-capture", session, token);
                assertThat(result.disposition()).as(result.toString()).isEqualTo(GrpcVideoSourceCapture.Disposition.OUTCOME_UNKNOWN);
                assertThat(provider.calls()).isEqualTo(2);
                var committed = runtime.stream("tenant-capture", session).orElseThrow();
                assertThat(committed.sourceCursor()).isEqualTo(42L);
                assertThat(committed.lastSequence()).isEqualTo(8L);
                assertThat(committed.sourcePresentationTime().ticks()).isEqualTo(3003L);
                assertThat(committed.sourcePresentationTime().timebaseDenominator()).isEqualTo(90000L);
                assertThat(reader.readback(request, 43, 9).authorization()).isEqualTo(GrpcVideoSourceCapture.Authorization.REVOKED);
                assertThatThrownBy(() -> reader.readBatch(request, start, 1, payload.length))
                        .isInstanceOf(StatusRuntimeException.class);
            } finally {
                server.shutdownNow();
            }
        }
    }

    @Test
    void concurrentMutualTlsVideoCapturesKeepIndependentNativeCheckpoints(@TempDir Path dir) throws Exception {
        var file = dir.resolve("frame.jpg");
        var image = new java.awt.image.BufferedImage(16, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
        assertThat(javax.imageio.ImageIO.write(image, "jpeg", file.toFile())).isTrue();
        byte[] payload = Files.readAllBytes(file);
        Files.write(file, payload, java.nio.file.StandardOpenOption.APPEND);
        var timing = VideoTiming.newBuilder().setTicks(3003).setNumerator(1).setDenominator(90000)
                .setKeyFrame(true).build();
        var nextTiming = timing.toBuilder().setTicks(6006).build();
        verifyConcurrentVideo(dir, file, List.of(segment(0, payload, timing),
                segment(payload.length, payload, nextTiming)), "device-clock-v2");
    }

    @Test
    void concurrentMutualTlsVideoReconnectUsesVerifiedContainerClock(@TempDir Path dir) throws Exception {
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe"));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        var file = dir.resolve("native.mp4");
        var encode = new ProcessBuilder(ffmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=64x64:rate=25", "-frames:v", "3", "-c:v", "mpeg4", "-bf", "0", "-y", file.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!encode.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            encode.destroyForcibly();
            throw new AssertionError("native video fixture encoding timed out");
        }
        assertThat(encode.exitValue()).isZero();
        byte[] bytes = Files.readAllBytes(file);
        String digest = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        var clock = MediaDevGroundedClock.parse(MediaCaptureVideoClock.probe(ffprobe, file, List.of("-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate"),
                256 * 1024), digest);
        var frames = tools.jackson.databind.json.JsonMapper.builder().build().readTree(MediaCaptureVideoClock.probe(
                ffprobe, file, List.of("-select_streams", "v:0", "-show_frames", "-show_entries",
                        "frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data="), 4 * 1024 * 1024)).path("frames");
        var segments = new java.util.ArrayList<CaptureGrpcProvider.Segment>();
        for (var frame : frames) {
            long pts = Long.parseLong(frame.path("pts").asString());
            int offset = Integer.parseInt(frame.path("pkt_pos").asString());
            int length = Integer.parseInt(frame.path("pkt_size").asString());
            var timing = VideoTiming.newBuilder().setTicks(pts).setNumerator(clock.video().timebaseNum())
                    .setDenominator(clock.video().timebaseDen()).setKeyFrame(frame.path("key_frame").asInt() == 1).build();
            segments.add(segment(offset, java.util.Arrays.copyOfRange(bytes, offset, offset + length), timing));
        }
        // Native transport milliseconds follow the container clock, including a zero origin.
        for (int i = 0; i < segments.size(); i++) {
            var frame = segments.get(i);
            long millis = frame.video().getTicks() * frame.video().getNumerator() * 1000 / frame.video().getDenominator();
            segments.set(i, new CaptureGrpcProvider.Segment(frame.offset(), frame.length(), frame.sha256(), millis, frame.video()));
        }
        var scope = Scope.newBuilder().setKind(Scope.Kind.VIDEO).setClockEpoch(clock.clockId()).setSequenceStart(8).build();
        var verified = MediaCaptureVideoClock.verify(new CaptureGrpcProvider.Source(scope, 100, file, segments, true), digest, ffprobe);
        assertThat(verified.clockId()).isEqualTo(clock.clockId());
        assertThat(segments).hasSize(3);
        verifyConcurrentVideo(dir, file, segments, verified.clockId());
    }

    private static void verifyConcurrentVideo(Path dir, Path file, List<CaptureGrpcProvider.Segment> frames,
            String clock) throws Exception {
        issueTestIdentities(dir);
        var first = frames.get(0).video();
        var second = frames.get(1).video();
        var provider = new LocalAudioProvider();
        var sources = new java.util.concurrent.ConcurrentHashMap<Scope, CaptureGrpcProvider.Access>();
        try (var runtime = runtime(dir, provider, null, 64 * 1024)) {
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, requested) -> sources.getOrDefault(requested,
                            new CaptureGrpcProvider.Access(Decision.Status.DENIED, null)));
            try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                for (int count : List.of(1, 16, 64)) {
                    var ready = new java.util.concurrent.CyclicBarrier(count);
                    var tasks = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
                    var reconnectNanos = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
                    for (int i = 0; i < count; i++) {
                        long cursor = 100L + i;
                        var registration = openCanonical(runtime, provider, StreamKind.VIDEO, clock);
                        var session = registration.session().sessionId();
                        var scope = scope(session, Scope.Kind.VIDEO).toBuilder().setClockEpoch(clock).build();
                        sources.put(scope, new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED,
                                new CaptureGrpcProvider.Source(scope, cursor, file, frames, false)));
                        tasks.add(workers.submit(() -> {
                            try (var client = CaptureGrpcClient.connect("127.0.0.1", server.getPort(),
                                    dir.resolve("server.pem"), dir.resolve("client.pem"), dir.resolve("client.key"),
                                    Duration.ofSeconds(30))) {
                                ready.await(30, java.util.concurrent.TimeUnit.SECONDS);
                                runtime.connectStream(scope.getTenant(), session, registration.connectionToken());
                                var result = runtime.captureVideoSource(scope.getTenant(), scope.getPrincipal(), session,
                                        registration.connectionToken(), scope.getVersion(), client.video(scope.getWorkspace(), 8L, 1));
                                assertThat(result.disposition()).as(result.toString())
                                        .isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
                                var committed = runtime.stream(scope.getTenant(), session).orElseThrow();
                                assertThat(committed.sourcePresentationTime().ticks()).isEqualTo(first.getTicks());
                                assertThat(committed.sourcePresentationTime().timebaseDenominator()).isEqualTo(first.getDenominator());
                            }
                            long started = System.nanoTime();
                            runtime.connectStream(scope.getTenant(), session, registration.connectionToken());
                            try (var resumed = CaptureGrpcClient.connect("127.0.0.1", server.getPort(),
                                    dir.resolve("server.pem"), dir.resolve("client.pem"), dir.resolve("client.key"),
                                    Duration.ofSeconds(30))) {
                                var result = runtime.captureVideoSource(scope.getTenant(), scope.getPrincipal(), session,
                                        registration.connectionToken(), scope.getVersion(), resumed.video(scope.getWorkspace(), 9L, 1));
                                assertThat(result.disposition()).as(result.toString())
                                        .isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
                            }
                            long elapsed = System.nanoTime() - started;
                            reconnectNanos.add(elapsed);
                            assertThat(elapsed).isLessThan(Duration.ofSeconds(30).toNanos());
                            var committed = runtime.stream(scope.getTenant(), session).orElseThrow();
                            assertThat(committed.sourcePresentationTime().ticks()).isEqualTo(second.getTicks());
                            assertThat(committed.sourcePresentationTime().timebaseDenominator()).isEqualTo(second.getDenominator());
                            return committed.sourceCursor();
                        }));
                    }
                    for (int i = 0; i < count; i++) {
                        assertThat(tasks.get(i).get(60, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(101L + i);
                    }
                    assertThat(provider.calls()).isEqualTo(2 * sources.size());
                    var sorted = reconnectNanos.stream().mapToLong(Long::longValue).sorted().toArray();
                    assertThat(sorted).hasSize(count);
                    System.out.printf("VIDEO_MTLS clients=%d reconnectP95Ms=%d reconnectMaxMs=%d%n", count,
                            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(sorted[(int) Math.ceil(count * .95) - 1]),
                            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(sorted[count - 1]));
                }
            } finally {
                server.shutdownNow();
            }
        }
    }

    @Test
    void concurrentMutualTlsCapturesKeepIndependentCanonicalCheckpoints(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        byte[] samples = new byte[]{0, 0, 12, 1, 42, 0, 0, 0};
        var file = dir.resolve("samples.wav");
        var format = new javax.sound.sampled.AudioFormat(16000, 16, 1, true, false);
        try (var audio = new javax.sound.sampled.AudioInputStream(
                new java.io.ByteArrayInputStream(samples), format, samples.length / 2)) {
            javax.sound.sampled.AudioSystem.write(audio, javax.sound.sampled.AudioFileFormat.Type.WAVE, file.toFile());
        }
        var segment = segment(0, Files.readAllBytes(file), null);
        var provider = new LocalAudioProvider();
        var sources = new java.util.concurrent.ConcurrentHashMap<Scope, CaptureGrpcProvider.Access>();
        try (var runtime = runtime(dir, provider)) {
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, requested) -> sources.getOrDefault(requested,
                            new CaptureGrpcProvider.Access(Decision.Status.DENIED, null)));
            try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                for (int count : List.of(1, 16, 64)) {
                    var ready = new java.util.concurrent.CyclicBarrier(count);
                    var tasks = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
                    for (int i = 0; i < count; i++) {
                        long cursor = 100L + i;
                        var registration = openCanonical(runtime, provider);
                        var scope = scope(registration.session().sessionId(), Scope.Kind.AUDIO);
                        sources.put(scope, new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED,
                                new CaptureGrpcProvider.Source(scope, cursor, file, List.of(segment), false)));
                        tasks.add(workers.submit(() -> {
                            try (var client = CaptureGrpcClient.connect("127.0.0.1", server.getPort(),
                                    dir.resolve("server.pem"), dir.resolve("client.pem"), dir.resolve("client.key"),
                                    Duration.ofSeconds(15))) {
                                ready.await(20, java.util.concurrent.TimeUnit.SECONDS);
                                runtime.connectStream(scope.getTenant(), scope.getSession(), registration.connectionToken());
                                var result = client.captureAudio(runtime, scope.getTenant(), scope.getPrincipal(),
                                        scope.getSession(), registration.connectionToken(), scope.getVersion());
                                assertThat(result.disposition()).as(result.toString())
                                        .isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
                                return runtime.stream(scope.getTenant(), scope.getSession()).orElseThrow().sourceCursor();
                            }
                        }));
                    }
                    for (int i = 0; i < count; i++) {
                        assertThat(tasks.get(i).get(45, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(100L + i);
                    }
                    assertThat(provider.calls()).isEqualTo(sources.size());
                }
                for (byte[] bytes : provider.payloads) {
                    try (var decoded = javax.sound.sampled.AudioSystem.getAudioInputStream(
                            new java.io.ByteArrayInputStream(bytes))) {
                        assertThat(decoded.getFormat().getSampleRate()).isEqualTo(16000f);
                        assertThat(decoded.readAllBytes()).isEqualTo(samples);
                    }
                }
            } finally {
                server.shutdownNow();
            }
        }
    }

    private static CaptureGrpcProvider.Segment segment(long offset, byte[] bytes, VideoTiming timing) {
        return new CaptureGrpcProvider.Segment(offset, bytes.length, MediaDevProjectRenderRuntime.sha256Hex(bytes),
                1234 + offset, timing);
    }

    @Test void mixedCaptureUsesOneDurableCursorAndRejectsChangedSourceAfterReconnect(@TempDir Path dir) throws Exception {
        issueTestIdentities(dir);
        var provider = new LocalAudioProvider();
        var consent = new MediaRuntimeContracts.MediaConsentAuthority() {
            public String authorityId() { return "test-consent"; }
            public boolean ready() { return true; }
            public boolean productionEligible() { return false; }
            public MediaRuntimeContracts.ConsentDecision verify(String tenant, String principal,
                    MediaGovernanceContext governance, String operation) {
                var now = Instant.now();
                return new MediaRuntimeContracts.ConsentDecision(true, authorityId(), governance.consentId(),
                        now, now.plusSeconds(60), Set.of(governance.purpose()), Set.of("local"), false, false);
            }
        };
        try (var runtime = runtime(dir, provider, consent)) {
            var opened = openCanonical(runtime, provider, StreamKind.MULTIMODAL);
            String id = opened.session().sessionId(), token = opened.connectionToken();
            runtime.connectStream("tenant-capture", id, token);
            var scope = scope(id, Scope.Kind.MULTIMODAL);
            byte[] a = {1, 2}, v = {3, 4}, b = {5, 6};
            var file = Files.write(dir.resolve("av.bin"), new byte[]{1, 2, 3, 4, 5, 6});
            var timing = VideoTiming.newBuilder().setTicks(1236).setNumerator(1).setDenominator(1000)
                    .setKeyFrame(true).build();
            var source = new CaptureGrpcProvider.Source(scope, 17, file, List.of(
                    segment(0, a, null), segment(2, v, timing), segment(4, b, null)), true);
            var access = new AtomicReference<>(source);
            var server = CaptureGrpcProvider.start(0, dir.resolve("client.pem"), dir.resolve("server.pem"),
                    dir.resolve("server.key"), runtime, (peer, requested) -> requested.equals(scope)
                            ? new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, access.get())
                            : new CaptureGrpcProvider.Access(Decision.Status.DENIED, null));
            try {
                try (var client = connect(dir, server.getPort(), "client")) {
                    var session = runtime.stream("tenant-capture", "principal-capture", id).orElseThrow();
                    var first = client.captureMixed(runtime, session, token, scope.getWorkspace(),
                            scope.getSource(), "v1", scope.getClockEpoch(), 8);
                    assertThat(first.disposition()).as(first.toString()).isEqualTo("ACCEPTED");
                    assertThat(client.inspectCommitted(scope, 8).getStatus()).isEqualTo(Decision.Status.AUTHORIZED);
                    assertThat(client.inspectCommitted(scope.toBuilder().setVersion("v2").build(), 8).getStatus())
                            .isEqualTo(Decision.Status.DENIED);
                }
                runtime.connectStream("tenant-capture", id, token);
                try (var resumed = connect(dir, server.getPort(), "client")) {
                    var session = runtime.stream("tenant-capture", "principal-capture", id).orElseThrow();
                    var second = resumed.captureMixed(runtime, session, token, scope.getWorkspace(),
                            scope.getSource(), "v1", scope.getClockEpoch(), 9);
                    assertThat(second.disposition()).as(second.toString()).isEqualTo("ACCEPTED");
                    var committed = runtime.stream("tenant-capture", "principal-capture", id).orElseThrow();
                    assertThat(committed.sourceCursor()).isEqualTo(18L);
                    assertThat(committed.lastFrameModality()).isEqualTo(MediaRuntimeContracts.StreamFrameModality.VIDEO);
                    assertThat(resumed.inspectCommitted(scope, 8).getStatus()).isEqualTo(Decision.Status.AUTHORIZED);
                    var changedFirst = new CaptureGrpcProvider.Segment(0, 2,
                            MediaDevProjectRenderRuntime.sha256Hex(new byte[]{9, 2}), 1234, null);
                    access.set(new CaptureGrpcProvider.Source(scope, 17, file,
                            List.of(changedFirst, source.frames().get(1), source.frames().get(2)), true));
                    assertThat(resumed.inspectCommitted(scope, 8).getStatus()).isEqualTo(Decision.Status.UNKNOWN);
                    var refused = resumed.captureMixed(runtime, committed, token, scope.getWorkspace(),
                            scope.getSource(), "v1", scope.getClockEpoch(), 10);
                    assertThat(refused.disposition()).isNotEqualTo("ACCEPTED");
                    assertThat(provider.calls()).isEqualTo(2);
                    access.set(source);
                    assertThat(resumed.captureMixed(runtime, committed, token, scope.getWorkspace(),
                            scope.getSource(), "v1", scope.getClockEpoch(), 10).disposition()).isEqualTo("ACCEPTED");
                    var last = runtime.stream("tenant-capture", "principal-capture", id).orElseThrow();
                    assertThat(resumed.captureMixed(runtime, last, token, scope.getWorkspace(),
                            scope.getSource(), "v1", scope.getClockEpoch(), 11).disposition()).isEqualTo("EOS");
                    assertThat(provider.calls()).isEqualTo(4);
                }
            } finally {
                server.shutdownNow();
            }
        }
    }

    private static Scope scope(String session, Scope.Kind kind) {
        return Scope.newBuilder().setKind(kind).setTenant("tenant-capture").setWorkspace("workspace-capture")
                .setSession(session).setPurpose("media.stream.audio.capture").setPrincipal("principal-capture")
                .setSource("capture://device-7/session@v4").setSequenceStart(8).setClockEpoch("device-clock-v2")
                .setVersion("v1").build();
    }

    @Test
    void hostCaptureRefusesPartialConfigurationOrChangedDeviceBeforeContactingPeer(@TempDir Path dir)
            throws Exception {
        assertThat(MediaGrpcCapture.compose(java.util.Map.of())).isEmpty();
        assertThatThrownBy(() -> MediaGrpcCapture.compose(java.util.Map.of("MEDIA_CAPTURE_GRPC_HOST", "localhost")))
                .isInstanceOf(IllegalArgumentException.class);
        issueTestIdentities(dir);
        var provider = new LocalAudioProvider();
        try (var runtime = runtime(dir, provider)) {
            var registration = openCanonical(runtime, provider);
            String session = registration.session().sessionId();
            String token = registration.connectionToken();
            runtime.connectStream("tenant-capture", session, token);
            var env = captureEnvironment(dir, 1, scope(session, Scope.Kind.AUDIO));
            Path key = dir.resolve("client.key");
            if (Files.getFileAttributeView(key, java.nio.file.attribute.PosixFileAttributeView.class) != null) {
                var link = Files.createSymbolicLink(dir.resolve("linked.key"), key);
                env.put("MEDIA_CAPTURE_GRPC_CLIENT_KEY", link.toString());
                assertThatThrownBy(() -> runtime.configureGrpcCapture(env)).isInstanceOf(IllegalArgumentException.class);
                env.put("MEDIA_CAPTURE_GRPC_CLIENT_KEY", key.toString());
                Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
                assertThatThrownBy(() -> runtime.configureGrpcCapture(env)).isInstanceOf(IllegalArgumentException.class);
                Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
            env.put("MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_REF", "capture://other-device");
            runtime.configureGrpcCapture(env);
            assertThatThrownBy(() -> runtime.configureGrpcCapture(env)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> runtime.captureAudioSource("tenant-capture", "principal-capture", session, token))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> runtime.captureVideoSource("tenant-capture", "principal-capture", session, token))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(provider.calls()).isZero();
        }
    }

    private static java.util.Map<String, String> captureEnvironment(Path dir, int port, Scope scope) {
        String prefix = "MEDIA_CAPTURE_GRPC_" + scope.getKind().name() + "_";
        return new java.util.HashMap<>(java.util.Map.of(
                "MEDIA_CAPTURE_GRPC_HOST", "127.0.0.1", "MEDIA_CAPTURE_GRPC_PORT", Integer.toString(port),
                "MEDIA_CAPTURE_GRPC_TRUST_ROOTS", dir.resolve("server.pem").toString(),
                "MEDIA_CAPTURE_GRPC_CLIENT_CERT", dir.resolve("client.pem").toString(),
                "MEDIA_CAPTURE_GRPC_CLIENT_KEY", dir.resolve("client.key").toString(),
                prefix + "SOURCE_REF", scope.getSource(), prefix + "SOURCE_VERSION", scope.getVersion(),
                prefix + "CLOCK_EPOCH", scope.getClockEpoch(), prefix + "SEQUENCE_START", "8"));
    }

    private static CaptureGrpcClient connect(Path dir, int port, String identity) throws Exception {
        return CaptureGrpcClient.connect("127.0.0.1", port, dir.resolve("server.pem"), dir.resolve(identity + ".pem"),
                dir.resolve(identity + ".key"), Duration.ofSeconds(4));
    }

    private static void issueTestIdentities(Path dir) throws Exception {
        for (String peer : List.of("server", "client", "untrusted")) {
            var openssl = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                    "-addext", "subjectAltName=IP:127.0.0.1").directory(dir.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertThat(openssl.waitFor()).isZero();
        }
    }

    private static MediaRuntime runtime(java.nio.file.Path root, LocalAudioProvider provider) {
        return runtime(root, provider, null);
    }

    private static MediaRuntime runtime(Path root, LocalAudioProvider provider,
                                        MediaRuntimeContracts.MediaConsentAuthority authority) {
        return runtime(root, provider, authority, 1_024);
    }

    private static MediaRuntime runtime(Path root, LocalAudioProvider provider,
                                        MediaRuntimeContracts.MediaConsentAuthority authority, int chunkBytes) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, chunkBytes, chunkBytes, chunkBytes,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), authority,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
    }

    private static MediaRuntimeContracts.StreamSessionRegistration openCanonical(
            MediaRuntime runtime, LocalAudioProvider provider) {
        return openCanonical(runtime, provider, StreamKind.AUDIO);
    }

    private static MediaRuntimeContracts.StreamSessionRegistration openCanonical(
            MediaRuntime runtime, LocalAudioProvider provider, StreamKind kind) {
        return openCanonical(runtime, provider, kind, "device-clock-v2");
    }

    private static MediaRuntimeContracts.StreamSessionRegistration openCanonical(
            MediaRuntime runtime, LocalAudioProvider provider, StreamKind kind, String clock) {
        var sessionRequest = new StreamSessionRequest(
                "tenant-capture", "principal-capture", "capture-source-test", kind,
                provider.providerId(), kind == StreamKind.VIDEO ? 64 * 1024 : 1024, Duration.ofSeconds(30), kind == StreamKind.MULTIMODAL
                        ? Map.of("capture.grpc.versionDigest", MediaDevProjectRenderRuntime.sha256Hex(
                                "v1".getBytes(java.nio.charset.StandardCharsets.UTF_8))) : Map.of(),
                new MediaGovernanceContext("consent-capture", "media.stream.audio.capture",
                        "local", Set.of("local"), false, false), clock);
        return runtime.openCanonicalStreamSession(
                new CanonicalStreamSessionOpenRequest(
                        sessionRequest, "capture://device-7/session@v4", 8),
                new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        "tenant-capture", "principal-capture", Instant.now()),
                "workspace-capture");
    }

    private static final class AuthorizedSource implements GrpcAudioSourceCapture.AuthenticatedGrpcSource {
        private final boolean wrongClock;
        private volatile boolean revoked;
        private final AtomicReference<GrpcAudioSourceCapture.Request> request = new AtomicReference<>();
        private final AtomicInteger readbacks = new AtomicInteger();
        private final AtomicInteger batches = new AtomicInteger();
        private volatile long authorizedCursor;
        private volatile long authorizedSequence;

        private AuthorizedSource(boolean wrongClock) {
            this.wrongClock = wrongClock;
        }

        @Override
        public GrpcAudioSourceCapture.Readback readback(
                GrpcAudioSourceCapture.Request request, long requestedSourceCursor, long requestedMediaSequence) {
            this.request.set(request);
            readbacks.incrementAndGet();
            authorizedCursor = requestedSourceCursor < 0 ? 0 : requestedSourceCursor;
            authorizedSequence = requestedMediaSequence;
            if (revoked) {
                return new GrpcAudioSourceCapture.Readback(GrpcAudioSourceCapture.Authorization.REVOKED,
                        null, authorizedCursor, authorizedSequence);
            }
            return new GrpcAudioSourceCapture.Readback(
                    GrpcAudioSourceCapture.Authorization.AUTHORIZED,
                    request.sourceVersion(), authorizedCursor, requestedMediaSequence,
                    request.streamId(), request.sourceRef(), request.sequenceStart(),
                    wrongClock ? "different-device-clock" : request.clockDomainRef());
        }

        @Override
        public GrpcAudioSourceCapture.Batch readBatch(
                GrpcAudioSourceCapture.Request request,
                GrpcAudioSourceCapture.Readback admittedReadback,
                int maxFrames,
                long maxBytes) {
            batches.incrementAndGet();
            return new GrpcAudioSourceCapture.Batch(List.of(new GrpcAudioSourceCapture.SourceFrame(
                    request.sourceVersion(), authorizedCursor, Math.toIntExact(authorizedSequence),
                    1_234L, new byte[] {1, 2, 3}, request.streamId(), request.sourceRef(),
                    request.sequenceStart(), request.clockDomainRef())), false);
        }

        private int readbacks() { return readbacks.get(); }
        private int batches() { return batches.get(); }
    }

    private static final class LocalAudioProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private boolean backpressure;
        private final List<byte[]> payloads = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        private Runnable onAccept = () -> {};

        @Override public String providerId() { return "local-audio-capture-test"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO, StreamKind.VIDEO, StreamKind.MULTIMODAL); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(
                StreamContext context, com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            payloads.add(frame.payload());
            onAccept.run();
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), frame.payload().length, backpressure));
        }

        private int calls() { return calls.get(); }
    }
}
