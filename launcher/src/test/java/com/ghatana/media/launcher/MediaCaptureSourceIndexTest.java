package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaCaptureSourceIndexTest {
    @TempDir Path directory;

    @Test void v3BindsOnlyTheSessionThroughCurrentDisclosure() throws Exception {
        byte[] peer = "test-peer".getBytes(StandardCharsets.UTF_8);
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(peer);
        byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(48_000, 2, new short[]{1, 2, 3, 4}));
        Path source = Files.write(directory.resolve("v3.wav"), wav);
        String digest = hash(wav);
        String clock = MediaDevSourceClockEvidence.clockId(digest, 2);
        Path index = Files.writeString(directory.resolve("v3.json"), """
                {"schemaVersion":"media.capture.source-index.v3","sources":[{
                  "peerSha256":"%s","tenant":"tenant","principal":"principal","workspace":"workspace",
                  "purpose":"capture","source":"artifact","version":"version","clockEpoch":"%s",
                  "kind":"AUDIO","sequenceStart":0,"firstCursor":0,"file":"%s","fileSha256":"%s",
                  "sealed":true,"frames":[{"offset":44,"length":8,"sha256":"%s","transportMillis":0}]
                }]}
                """.formatted(hash(peer), clock, source, digest, hash(java.util.Arrays.copyOfRange(wav, 44, 52))));
        var authorized = new AtomicBoolean(true);
        var authority = MediaCaptureSourceIndex.load(index, hash(Files.readAllBytes(index)),
                (scope, sha) -> authorized.get() && scope.getSession().equals("session") && digest.equals(sha));
        var scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch(clock).setKind(Scope.Kind.AUDIO).setSequenceStart(0).build();
        assertThat(authority.resolve(certificate, scope).source().scope()).isEqualTo(scope);
        assertThat(authority.resolve(certificate, scope.toBuilder().setSession("other").build()).status())
                .isEqualTo(Decision.Status.REVOKED);
        assertThat(authority.resolve(certificate, scope.toBuilder().setWorkspace("other").build()).status())
                .isEqualTo(Decision.Status.DENIED);
        authorized.set(false);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
    }

    @Test void exactPeerSourceAndCurrentDisclosureAreRequiredOnEveryRead() throws Exception {
        byte[] peer = "unit-test-peer".getBytes(StandardCharsets.UTF_8);
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(peer);
        var other = mock(X509Certificate.class);
        when(other.getEncoded()).thenReturn("other-peer".getBytes(StandardCharsets.UTF_8));
        Path source = Files.write(directory.resolve("source.pcm"), new byte[]{1, 2, 3, 4});
        Path index = directory.resolve("index.json");
        String document = """
                {"schemaVersion":"media.capture.source-index.v1","sources":[{
                  "peerSha256":"%s","tenant":"tenant","principal":"principal","workspace":"workspace",
                  "session":"session","purpose":"capture","source":"artifact","version":"version",
                  "clockEpoch":"clock","kind":"AUDIO","sequenceStart":0,"firstCursor":10,
                  "file":"%s","fileSha256":"%s","sealed":true,
                  "frames":[{"offset":0,"length":4,"sha256":"%s","transportMillis":0}]
                }]}
                """.formatted(hash(peer), source, hash(Files.readAllBytes(source)), hash(Files.readAllBytes(source)));
        Files.writeString(index, document);
        String pin = hash(Files.readAllBytes(index));
        AtomicBoolean allowed = new AtomicBoolean(true);
        var authority = MediaCaptureSourceIndex.load(index, pin, (scope, digest) ->
                allowed.get() && digest.equals(hashUnchecked(new byte[]{1, 2, 3, 4})));
        Scope scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch("clock").setKind(Scope.Kind.AUDIO).setSequenceStart(0).build();
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        assertThat(authority.resolve(other, scope).status()).isEqualTo(Decision.Status.DENIED);
        assertThat(authority.resolve(certificate, scope.toBuilder().setVersion("other").build()).status())
                .isEqualTo(Decision.Status.DENIED);
        allowed.set(false);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        var unavailable = MediaCaptureSourceIndex.load(index, pin, (s, digest) -> { throw new IllegalStateException(); });
        assertThat(unavailable.resolve(certificate, scope).status()).isEqualTo(Decision.Status.UNKNOWN);
        assertThatThrownBy(() -> MediaCaptureSourceIndex.load(index, "0".repeat(64), (s, d) -> true))
                .isInstanceOf(SecurityException.class);
        String originalDigest = hash(Files.readAllBytes(source));
        String invalidFrame = document.replace("\"sha256\":\"" + originalDigest + "\"",
                "\"sha256\":\"" + "0".repeat(64) + "\"");
        Files.writeString(index, invalidFrame);
        assertThatThrownBy(() -> MediaCaptureSourceIndex.load(index, hash(Files.readAllBytes(index)), (s, d) -> true))
                .isInstanceOf(SecurityException.class).hasMessageContaining("frame");
        Files.write(source, new byte[]{4, 3, 2, 1});
        Files.writeString(index, document);
        assertThatThrownBy(() -> MediaCaptureSourceIndex.load(index, pin, (s, d) -> true))
                .isInstanceOf(SecurityException.class);
    }

    @Test void absentConfigurationDoesNotStartAServerAndPartialConfigurationFails() {
        assertThat(MediaCaptureSourceServer.compose(Map.of(), null, null)).isEmpty();
        assertThatThrownBy(() -> MediaCaptureSourceServer.compose(Map.of("MEDIA_CAPTURE_SOURCE_PORT", "1234"), null, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void nativePcmClockRejectsInventedTimesMissingSamplesAndChangedEpoch() throws Exception {
        byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(48_000, 2, new short[192]));
        String digest = hash(wav);
        Path file = Files.write(directory.resolve("clock.wav"), wav);
        String clock = MediaDevSourceClockEvidence.clockId(digest, 96);
        Scope scope = Scope.newBuilder().setKind(Scope.Kind.AUDIO).setClockEpoch(clock).setSequenceStart(0).build();
        String firstHash = hash(java.util.Arrays.copyOfRange(wav, 44, 236));
        String secondHash = hash(java.util.Arrays.copyOfRange(wav, 236, 428));
        var first = new CaptureGrpcProvider.Segment(44, 192, firstHash, 0, null);
        var second = new CaptureGrpcProvider.Segment(236, 192, secondHash, 1, null);
        var source = new CaptureGrpcProvider.Source(scope, 0, file, List.of(first, second), true);
        var verified = MediaCapturePcmClock.verify(source, digest);
        assertThat(verified.clockId()).isEqualTo(clock);
        assertThat(verified.durationTicks()).isEqualTo(96);
        assertThat(verified.evidenceRef()).matches("sha256:[a-f0-9]{64}");
        var wrongTime = new CaptureGrpcProvider.Segment(236, 192, secondHash, 2, null);
        assertThatThrownBy(() -> MediaCapturePcmClock.verify(
                new CaptureGrpcProvider.Source(scope, 0, file, List.of(first, wrongTime), true), digest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCapturePcmClock.verify(
                new CaptureGrpcProvider.Source(scope, 0, file, List.of(first), true), digest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCapturePcmClock.verify(
                new CaptureGrpcProvider.Source(scope.toBuilder().setClockEpoch("other").build(), 0, file,
                        List.of(first, second), true), digest)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCapturePcmClock.verify(
                new CaptureGrpcProvider.Source(scope, 0, file, List.of(first, second), false), digest))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void canonicalSourceRightsAndConsentAreRecheckedForTheExactArtifact() throws Exception {
        byte[] peer = "test-peer".getBytes(StandardCharsets.UTF_8);
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(peer);
        byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(48_000, 2, new short[]{1, 2, 3, 4}));
        Path source = Files.write(directory.resolve("source.wav"), wav);
        String digest = hash(Files.readAllBytes(source));
        String clock = MediaDevSourceClockEvidence.clockId(digest, 2);
        String clockRef = "sha256:" + "a".repeat(64);
        Path index = Files.writeString(directory.resolve("index.json"), """
                {"schemaVersion":"media.capture.source-index.v1","sources":[{
                  "peerSha256":"%s","tenant":"tenant","principal":"principal","workspace":"workspace",
                  "session":"session","purpose":"capture","source":"artifact","version":"version",
                  "clockEpoch":"%s","kind":"AUDIO","sequenceStart":0,"firstCursor":10,
                  "file":"%s","fileSha256":"%s","sealed":true,
                  "frames":[{"offset":44,"length":8,"sha256":"%s","transportMillis":0}]
                }]}
                """.formatted(hash(peer), clock, source, digest, hash(java.util.Arrays.copyOfRange(wav, 44, 52))));
        Scope scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch(clock).setKind(Scope.Kind.AUDIO).setSequenceStart(0).build();
        var runtime = mock(MediaRuntime.class);
        var session = mock(StreamSession.class);
        var artifact = mock(MediaArtifact.class);
        // Synthetic DEV-only attestation exercises the real resolver and revocation path.
        var rights = new MediaRightsConsentAuthority(new InMemoryMediaRightsAttestationStore(), java.time.Clock.systemUTC());
        var testOwner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant", "principal", java.time.Instant.now());
        var attestation = rights.attest(testOwner, new MediaRightsConsentAuthority.AttestRequest(
                "artifact", "version", digest, MediaRightsConsentContracts.StatementKind.MEDIA_RIGHTS,
                Set.of(MediaRightsConsentContracts.Scope.PROCESSING), "Synthetic test fixture only", null, null, null));
        when(runtime.stream("tenant", "principal", "session")).thenReturn(Optional.of(session));
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture"));
        when(session.sourceRef()).thenReturn("artifact");
        when(session.clockDomainRef()).thenReturn(clock);
        when(session.streamKind()).thenReturn(com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.AUDIO);
        when(runtime.streamWorkspaceId("tenant", "principal", "session")).thenReturn(Optional.of("workspace"));
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(runtime.artifact("tenant", "principal", new MediaArtifactVersionReference("artifact", "version")))
                .thenReturn(Optional.of(artifact));
        when(artifact.artifactId()).thenReturn("artifact");
        when(artifact.versionId()).thenReturn("version");
        when(artifact.sha256()).thenReturn(digest);
        when(artifact.metadata()).thenReturn(Map.of("masterSchema", MediaDevMasterRuntime.SCHEMA_MASTER,
                "kind", MediaDevMasterRuntime.KIND_WAV, "scope", "DEV_ONLY", "sourceClockId", clock,
                "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", 2,
                "sourceClockEvidenceRef", clockRef, "sourceClockMappingEvidenceRef", clockRef));
        var sourceRights = mock(MediaSourceRightsAdministration.class);
        var record = nonhumanRecord("tenant", "artifact", "version", digest, "principal", "workspace", "capture", clockRef, null);
        when(sourceRights.ready()).thenReturn(true);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(record));
        var request = new MediaRightsConsentContracts.ResolutionRequest("tenant", "artifact", "version", digest,
                MediaRightsConsentContracts.Scope.PROCESSING, "capture");
        assertThat(rights.resolve(request).admitted()).isTrue();
        var authority = MediaCaptureSourceIndex.load(index, hash(Files.readAllBytes(index)), runtime, rights, sourceRights);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);

        // A slow rights resolver can overlap a separate consent or source-holder revocation.
        var consentRevoked = new AtomicBoolean();
        var sourceRevoked = new AtomicBoolean();
        var revokeConsentOnResolve = new AtomicBoolean(true);
        var revokeSourceOnResolve = new AtomicBoolean();
        when(runtime.captureSourceConsentAllowed(session)).thenAnswer(call -> !consentRevoked.get());
        when(runtime.terminalReceiptDisclosureAllowed(session)).thenAnswer(call -> !consentRevoked.get());
        when(sourceRights.record("tenant", "artifact", "version"))
                .thenAnswer(call -> sourceRevoked.get() ? Optional.empty() : Optional.of(record));
        var slowRights = mock(MediaRightsConsentContracts.RightsConsentResolver.class);
        when(slowRights.resolve(request)).thenAnswer(call -> {
            var resolution = rights.resolve(request);
            if (revokeConsentOnResolve.get()) consentRevoked.set(true);
            if (revokeSourceOnResolve.get()) sourceRevoked.set(true);
            return resolution;
        });
        var changingAuthority = MediaCaptureSourceIndex.load(index, hash(Files.readAllBytes(index)), runtime,
                slowRights, sourceRights);
        assertThat(changingAuthority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        consentRevoked.set(false);
        assertThat(changingAuthority.resolveReceipt(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        consentRevoked.set(false);
        revokeConsentOnResolve.set(false);
        revokeSourceOnResolve.set(true);
        assertThat(changingAuthority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        sourceRevoked.set(false);
        revokeSourceOnResolve.set(false);

        // An expired processing lease must not disclose frames. A separately authorized
        // metadata receipt can still reconcile the exact durable prefix while consent is current.
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(false);
        when(runtime.terminalReceiptDisclosureAllowed(session)).thenReturn(true);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        assertThat(authority.resolveReceipt(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        assertThat(authority.resolveReceipt(null, scope).status()).isEqualTo(Decision.Status.DENIED);
        assertThat(authority.resolveReceipt(certificate, scope.toBuilder().setSession("other").build()).status())
                .isEqualTo(Decision.Status.DENIED);
        when(runtime.terminalReceiptDisclosureAllowed(session)).thenReturn(false);
        assertThat(authority.resolveReceipt(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(runtime.terminalReceiptDisclosureAllowed(session)).thenReturn(true);
        var now = java.time.Instant.now();
        String recordedClockRef = MediaCapturePcmClock.verify(new CaptureGrpcProvider.Source(scope, 10, source,
                List.of(new CaptureGrpcProvider.Segment(44, 8, hash(java.util.Arrays.copyOfRange(wav, 44, 52)), 0, null)), true),
                digest).evidenceRef();
        var human = new MediaSourceRightsAdministration.SourceRecord("tenant", "artifact", "version", digest,
                "principal", "principal", MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED, "consent-1",
                Set.of("stream:audio"), Set.of("capture"),
                Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:audio", "capture")),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), recordedClockRef, "consent-record", "principal",
                now, now.plusSeconds(300), 0, null, "workspace", "");
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(human));
        when(artifact.metadata()).thenReturn(Map.of("scope", "DEV_ONLY", "sourceClockId", clock,
                "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", 2,
                "sourceClockEvidenceRef", recordedClockRef, "sourceClockMappingEvidenceRef", recordedClockRef));
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture", "governance.consentId", "consent-1"));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture", "governance.consentId", "other-consent"));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(record));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(artifact.metadata()).thenReturn(Map.of("masterSchema", MediaDevMasterRuntime.SCHEMA_MASTER,
                "kind", MediaDevMasterRuntime.KIND_WAV, "scope", "DEV_ONLY", "sourceClockId", clock,
                "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", 2,
                "sourceClockEvidenceRef", clockRef, "sourceClockMappingEvidenceRef", clockRef));
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(
                nonhumanRecord("tenant", "artifact", "version", digest, "principal", "workspace", "capture", clockRef,
                        java.time.Instant.now())));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(
                nonhumanRecord("tenant", "artifact", "version", digest, "principal", "workspace", "capture",
                        "sha256:" + "b".repeat(64), null)));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(record));
        // The final consent read can block after the first rights resolution. Revoke the
        // separate rights attestation during that read and require the disclosure to fail.
        var consentReads = new java.util.concurrent.atomic.AtomicInteger();
        when(runtime.captureSourceConsentAllowed(session)).thenAnswer(call -> {
            if (consentReads.incrementAndGet() == 2) {
                rights.revoke(testOwner, attestation.attestation().attestationId(), "Synthetic test revocation");
            }
            return true;
        });
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        assertThat(consentReads.get()).isEqualTo(2);
        assertThat(rights.resolve(request).admitted()).isFalse();
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        assertThat(authority.resolveReceipt(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(false);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
    }

    @Test void nativeVideoClockRequiresExactDecodedPresentationTimingAndPackets() throws Exception {
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe"));
        Assumptions.assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path file = directory.resolve("generated.mp4");
        run(ffmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25",
                "-frames:v", "3", "-c:v", "mpeg4", "-bf", "0", "-y", file.toString());
        byte[] bytes = Files.readAllBytes(file);
        String digest = hash(bytes);
        var clock = MediaDevGroundedClock.parse(run(ffprobe.toString(), "-v", "error", "-of", "json", "-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate",
                file.toString()), digest);
        var json = tools.jackson.databind.json.JsonMapper.builder().build().readTree(run(ffprobe.toString(), "-v", "error",
                "-of", "json", "-select_streams", "v:0", "-show_frames", "-show_entries",
                "frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data=", file.toString()));
        var segments = new ArrayList<CaptureGrpcProvider.Segment>();
        for (var f : json.path("frames")) {
            long pts = f.path("pts").asLong();
            int offset = Integer.parseInt(f.path("pkt_pos").asString());
            int length = Integer.parseInt(f.path("pkt_size").asString());
            var timing = VideoTiming.newBuilder().setTicks(pts).setNumerator(clock.video().timebaseNum())
                    .setDenominator(clock.video().timebaseDen()).setKeyFrame(f.path("key_frame").asInt() == 1).build();
            segments.add(new CaptureGrpcProvider.Segment(offset, length, hash(Arrays.copyOfRange(bytes, offset, offset + length)),
                    pts * clock.video().timebaseNum() * 1000 / clock.video().timebaseDen(), timing));
        }
        var scope = Scope.newBuilder().setKind(Scope.Kind.VIDEO).setClockEpoch(clock.clockId()).setSequenceStart(0).build();
        var source = new CaptureGrpcProvider.Source(scope, 0, file, segments, true);
        var verified = MediaCaptureVideoClock.verify(source, digest, ffprobe);
        assertThat(verified.clockId()).isEqualTo(clock.clockId());
        assertThat(verified.evidenceRef()).matches("sha256:[0-9a-f]{64}");
        assertThat(verified.durationTicks()).isPositive();
        verifyVideoDisclosure(file, digest, segments, verified, ffprobe);
        var first = segments.getFirst();
        segments.set(0, new CaptureGrpcProvider.Segment(first.offset(), first.length(), first.sha256(), first.transportMillis(),
                first.video().toBuilder().setTicks(1).build()));
        assertThatThrownBy(() -> MediaCaptureVideoClock.verify(new CaptureGrpcProvider.Source(scope, 0, file, segments, true),
                digest, ffprobe)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("native presentation");
        assertThatThrownBy(() -> MediaCaptureVideoClock.verify(source, "0".repeat(64), ffprobe))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> MediaCaptureVideoClock.verify(new CaptureGrpcProvider.Source(scope, 0, file, source.frames(), false),
                digest, ffprobe)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void stagedVideoIndexLoadsAgainstTheRealNativeClock() throws Exception {
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe"));
        Assumptions.assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path resolvedFfmpeg = ffmpeg.toRealPath(), resolvedFfprobe = ffprobe.toRealPath();
        try {
            run("node", "--version");
        } catch (java.io.IOException unavailable) {
            Assumptions.assumeTrue(false, "Node is required for the deployment staging tool");
            return;
        }
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("scripts/media-dev-capture-index.mjs"))) root = root.getParent();
        assertThat(root).isNotNull();
        Path video = directory.resolve("native.mp4");
        run(resolvedFfmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25",
                "-frames:v", "3", "-c:v", "mpeg4", "-bf", "0", "-y", video.toString());
        String digest = hash(Files.readAllBytes(video));
        var clock = MediaDevGroundedClock.parse(run(resolvedFfprobe.toString(), "-v", "error", "-of", "json", "-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate",
                video.toString()), digest);
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        Path descriptor = directory.resolve("descriptor.json");
        Files.writeString(descriptor, json.writeValueAsString(Map.of("tenant", "tenant", "principal", "principal",
                "workspace", "workspace", "purpose", "capture", "source", "artifact", "version", "version",
                "fileSha256", digest, "kind", "VIDEO", "clockEpoch", clock.clockId())));
        Path staged = directory.resolve("staged");
        run("node", root.resolve("scripts/media-dev-capture-index.mjs").toString(), descriptor.toString(), video.toString(),
                root.resolve("libs/common/src/test/resources/tls/rotation-a-cert.pem").toString(),
                staged.toString(), resolvedFfprobe.toString());
        String index = Files.readString(staged.resolve("index.json")).replace(
                "/run/media/capture-source/" + digest + ".mp4", staged.resolve(digest + ".mp4").toString());
        Path hostIndex = Files.writeString(staged.resolve("host-index.json"), index);
        var runtime = mock(MediaRuntime.class);
        var rights = mock(com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver.class);
        var sourceRights = mock(MediaSourceRightsAdministration.class);
        assertThat(MediaCaptureSourceIndex.load(hostIndex, hash(Files.readAllBytes(hostIndex)), runtime, rights,
                sourceRights, resolvedFfprobe)).isNotNull();
        String wrongClock = clock.clockId().substring(0, clock.clockId().length() - 1)
                + (clock.clockId().endsWith("0") ? "1" : "0");
        Files.writeString(hostIndex, index.replace(clock.clockId(), wrongClock));
        String wrongPin = hash(Files.readAllBytes(hostIndex));
        assertThatThrownBy(() -> MediaCaptureSourceIndex.load(hostIndex, wrongPin, runtime, rights, sourceRights, resolvedFfprobe))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("native container clock");
    }

    private void verifyVideoDisclosure(Path file, String digest, List<CaptureGrpcProvider.Segment> segments,
            MediaCaptureVideoClock clock, Path ffprobe) throws Exception {
        var frames = segments.stream().map(s -> Map.of("offset", s.offset(), "length", s.length(),
                "sha256", s.sha256(), "transportMillis", s.transportMillis(), "video", Map.of("ticks", s.video().getTicks(),
                        "numerator", s.video().getNumerator(), "denominator", s.video().getDenominator(),
                        "keyFrame", s.video().getKeyFrame()))).toList();
        var entry = Map.ofEntries(Map.entry("peerSha256", hash("peer".getBytes(StandardCharsets.UTF_8))),
                Map.entry("tenant", "tenant"), Map.entry("principal", "principal"), Map.entry("workspace", "workspace"),
                Map.entry("session", "session"), Map.entry("purpose", "capture"), Map.entry("source", "artifact"),
                Map.entry("version", "version"), Map.entry("clockEpoch", clock.clockId()), Map.entry("kind", "VIDEO"),
                Map.entry("sequenceStart", 0), Map.entry("firstCursor", 10), Map.entry("file", file.toString()),
                Map.entry("fileSha256", digest), Map.entry("sealed", true), Map.entry("frames", frames));
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        Path index = Files.write(directory.resolve("video-index.json"), mapper.writeValueAsBytes(
                Map.of("schemaVersion", "media.capture.source-index.v1", "sources", List.of(entry))));
        var runtime = mock(MediaRuntime.class);
        var session = mock(StreamSession.class);
        var artifact = mock(MediaArtifact.class);
        var rights = mock(MediaRightsConsentContracts.RightsConsentResolver.class);
        var sourceRights = mock(MediaSourceRightsAdministration.class);
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn("peer".getBytes(StandardCharsets.UTF_8));
        when(runtime.stream("tenant", "principal", "session")).thenReturn(Optional.of(session));
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture", "governance.consentId", "consent-1"));
        when(session.sourceRef()).thenReturn("artifact");
        when(session.clockDomainRef()).thenReturn(clock.clockId());
        when(session.streamKind()).thenReturn(com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.VIDEO);
        when(runtime.streamWorkspaceId("tenant", "principal", "session")).thenReturn(Optional.of("workspace"));
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(runtime.artifact("tenant", "principal", new MediaArtifactVersionReference("artifact", "version")))
                .thenReturn(Optional.of(artifact));
        when(artifact.artifactId()).thenReturn("artifact");
        when(artifact.versionId()).thenReturn("version");
        when(artifact.sha256()).thenReturn(digest);
        when(artifact.metadata()).thenReturn(Map.of("scope", "DEV_ONLY", "sourceClockId", clock.clockId(),
                "sourceClockTimebaseNumerator", clock.numerator(), "sourceClockTimebaseDenominator", clock.denominator(),
                "sourceDurationTicks", clock.durationTicks(), "sourceClockEvidenceRef", clock.evidenceRef(),
                "sourceClockMappingEvidenceRef", clock.evidenceRef()));
        var now = java.time.Instant.now();
        var record = new MediaSourceRightsAdministration.SourceRecord("tenant", "artifact", "version", digest,
                "principal", "principal", MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                Set.of("stream:video"), Set.of("capture"),
                Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:video", "capture")),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), clock.evidenceRef(), "report-ref", "principal",
                now, now.plusSeconds(300), 0, null, "workspace", "");
        when(sourceRights.ready()).thenReturn(true);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(record));
        var request = new MediaRightsConsentContracts.ResolutionRequest("tenant", "artifact", "version", digest,
                MediaRightsConsentContracts.Scope.PROCESSING, "capture");
        when(rights.resolve(request)).thenReturn(new MediaRightsConsentContracts.Resolution(
                MediaRightsConsentContracts.Verdict.ADMITTED, Set.of(), List.of("test-attestation"), "test"));
        var scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch(clock.clockId()).setKind(Scope.Kind.VIDEO).setSequenceStart(0).build();
        String pin = hash(Files.readAllBytes(index));
        var authority = MediaCaptureSourceIndex.load(index, pin, runtime, rights, sourceRights, ffprobe);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        assertThat(MediaCaptureSourceIndex.load(index, pin, runtime, rights, sourceRights)
                .resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        var human = new MediaSourceRightsAdministration.SourceRecord("tenant", "artifact", "version", digest,
                "principal", "principal", MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED, "consent-1",
                Set.of("stream:video"), Set.of("capture"),
                Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:video", "capture")),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), clock.evidenceRef(), "consent-record", "principal",
                now, now.plusSeconds(300), 0, null, "workspace", "");
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(Optional.of(human));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture", "governance.consentId", "other-consent"));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture", "governance.consentId", "consent-1"));
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(false);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(rights.resolve(request)).thenReturn(new MediaRightsConsentContracts.Resolution(
                MediaRightsConsentContracts.Verdict.REVOKED, Set.of(), List.of(), "test"));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
    }

    private static byte[] run(String... command) throws Exception {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] result = process.getInputStream().readAllBytes();
        assertThat(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        return result;
    }

    static MediaSourceRightsAdministration.SourceRecord nonhumanRecord(String tenant, String artifact, String version,
            String digest, String principal, String workspace, String purpose, String clockRef, java.time.Instant revoked) {
        var now = java.time.Instant.now();
        return new MediaSourceRightsAdministration.SourceRecord(tenant, artifact, version, digest, principal, principal,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                Set.of("stream:audio"), Set.of(purpose),
                Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:audio", purpose)),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), clockRef, "report-ref", principal,
                now, now.plusSeconds(300), 0, revoked, workspace, "");
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String hashUnchecked(byte[] bytes) {
        try { return hash(bytes); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
