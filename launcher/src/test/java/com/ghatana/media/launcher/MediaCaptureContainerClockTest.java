package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaCaptureContainerClockTest {
    @Test void verifiesBothNativeStreamsAndRejectsChangedClockOrPacket(@TempDir Path directory) throws Exception {
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe"));
        Assumptions.assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path sourceFile = directory.resolve("av.mov");
        run(ffmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "0.12",
                "-c:v", "mpeg4", "-bf", "0", "-c:a", "pcm_s16le", "-f", "mov", "-y", sourceFile.toString());
        byte[] bytes = Files.readAllBytes(sourceFile);
        String digest = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        var clock = MediaDevGroundedClock.parse(run(ffprobe.toString(), "-v", "error", "-of", "json",
                "-show_entries", "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate",
                sourceFile.toString()), digest);
        var packets = JsonMapper.builder().build().readTree(run(ffprobe.toString(), "-v", "error", "-of", "json",
                "-show_packets", "-show_entries", "packet=stream_index,pts,pos,size,flags", sourceFile.toString())).path("packets");
        var frames = new ArrayList<CaptureGrpcProvider.Segment>();
        for (var packet : packets) {
            boolean video = packet.path("stream_index").asInt() == clock.video().index();
            var stream = video ? clock.video() : clock.audio();
            long pts = Long.parseLong(packet.path("pts").asString());
            int offset = Integer.parseInt(packet.path("pos").asString()), length = Integer.parseInt(packet.path("size").asString());
            var timing = video ? VideoTiming.newBuilder().setTicks(pts).setNumerator(stream.timebaseNum())
                    .setDenominator(stream.timebaseDen()).setKeyFrame(packet.path("flags").asString().contains("K")).build() : null;
            frames.add(new CaptureGrpcProvider.Segment(offset, length,
                    MediaDevProjectRenderRuntime.sha256Hex(Arrays.copyOfRange(bytes, offset, offset + length)),
                    pts * stream.timebaseNum() * 1000 / stream.timebaseDen(), timing));
        }
        var scope = Scope.newBuilder().setKind(Scope.Kind.MULTIMODAL).setClockEpoch(clock.clockId()).setSequenceStart(0)
                .setTenant("tenant").setPrincipal("principal").setWorkspace("workspace").setSession("session")
                .setSource("artifact").setVersion("version").setPurpose("capture").build();
        var source = new CaptureGrpcProvider.Source(scope, 0, sourceFile, frames, true);
        var verified = MediaCaptureContainerClock.verify(source, digest, ffprobe);
        assertThat(verified.clockId()).isEqualTo(clock.clockId());
        assertThat(verified.durationMicros()).isEqualTo(clock.containerDurationMicros());
        assertThat(verified.evidenceRef()).matches("sha256:[a-f0-9]{64}");
        var changed = new ArrayList<>(frames);
        var first = changed.getFirst();
        changed.set(0, new CaptureGrpcProvider.Segment(first.offset(), first.length(), first.sha256(),
                first.transportMillis() + 1, first.video()));
        assertThatThrownBy(() -> MediaCaptureContainerClock.verify(
                new CaptureGrpcProvider.Source(scope, 0, sourceFile, changed, true), digest, ffprobe))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("native source timeline");
        assertThatThrownBy(() -> MediaCaptureContainerClock.verify(source, "0".repeat(64), ffprobe))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> MediaCaptureContainerClock.verify(new CaptureGrpcProvider.Source(
                scope.toBuilder().setClockEpoch("other-clock").build(), 0, sourceFile, frames, true), digest, ffprobe))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shared container clock");
        verifySourceRights(directory, scope, source, digest, verified, ffprobe);
    }

    private static void verifySourceRights(Path directory, Scope scope, CaptureGrpcProvider.Source source,
            String digest, MediaCaptureContainerClock clock, Path ffprobe) throws Exception {
        byte[] peer = "capture-peer".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var certificate = mock(java.security.cert.X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(peer);
        var frames = new ArrayList<Map<String, Object>>();
        for (var segment : source.frames()) {
            var frame = new java.util.LinkedHashMap<String, Object>();
            frame.put("kind", segment.video() == null ? "AUDIO" : "VIDEO");
            frame.put("offset", segment.offset());
            frame.put("length", segment.length());
            frame.put("sha256", segment.sha256());
            frame.put("transportMillis", segment.transportMillis());
            if (segment.video() != null) {
                var timing = segment.video();
                frame.put("video", Map.of("ticks", timing.getTicks(), "numerator", timing.getNumerator(),
                        "denominator", timing.getDenominator(), "keyFrame", timing.getKeyFrame()));
            }
            frames.add(frame);
        }
        var entry = Map.ofEntries(Map.entry("peerSha256", MediaDevProjectRenderRuntime.sha256Hex(peer)),
                Map.entry("tenant", "tenant"), Map.entry("principal", "principal"), Map.entry("workspace", "workspace"),
                Map.entry("session", "session"), Map.entry("purpose", "capture"), Map.entry("source", "artifact"),
                Map.entry("version", "version"), Map.entry("clockEpoch", clock.clockId()), Map.entry("kind", "MULTIMODAL"),
                Map.entry("sequenceStart", 0), Map.entry("firstCursor", 0), Map.entry("file", source.file().toString()),
                Map.entry("fileSha256", digest), Map.entry("frames", frames), Map.entry("sealed", true));
        var json = JsonMapper.builder().build();
        Path index = Files.write(directory.resolve("index.json"), json.writeValueAsBytes(
                Map.of("schemaVersion", "media.capture.source-index.v2", "sources", List.of(entry))));
        var runtime = mock(MediaRuntime.class);
        var session = mock(StreamSession.class);
        var artifact = mock(MediaArtifact.class);
        var rights = mock(MediaRightsConsentContracts.RightsConsentResolver.class);
        var sourceRights = mock(MediaSourceRightsAdministration.class);
        when(runtime.stream("tenant", "principal", "session")).thenReturn(Optional.of(session));
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", MediaDevProjectRenderRuntime.sha256Hex(
                "version".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "governance.purpose", "capture"));
        when(session.sourceRef()).thenReturn("artifact");
        when(session.clockDomainRef()).thenReturn(clock.clockId());
        when(session.streamKind()).thenReturn(com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.MULTIMODAL);
        when(runtime.streamWorkspaceId("tenant", "principal", "session")).thenReturn(Optional.of("workspace"));
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(runtime.artifact("tenant", "principal", new MediaArtifactVersionReference("artifact", "version")))
                .thenReturn(Optional.of(artifact));
        when(artifact.artifactId()).thenReturn("artifact");
        when(artifact.versionId()).thenReturn("version");
        when(artifact.sha256()).thenReturn(digest);
        when(artifact.metadata()).thenReturn(Map.of("scope", "DEV_ONLY", "sourceClockId", clock.clockId(),
                "sourceClockTimebaseNumerator", 1, "sourceClockTimebaseDenominator", 1_000_000,
                "sourceDurationTicks", clock.durationMicros(), "sourceClockEvidenceRef", clock.evidenceRef(),
                "sourceClockMappingEvidenceRef", clock.evidenceRef()));
        var pairs = Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:multimodal", "capture"),
                new MediaSourceRightsAdministration.OperationPurposePair("stream:audio", "capture"),
                new MediaSourceRightsAdministration.OperationPurposePair("stream:video", "capture"));
        var partial = Set.of(new MediaSourceRightsAdministration.OperationPurposePair("stream:multimodal", "capture"),
                new MediaSourceRightsAdministration.OperationPurposePair("stream:audio", "capture"));
        when(sourceRights.ready()).thenReturn(true);
        when(sourceRights.record("tenant", "artifact", "version")).thenReturn(
                Optional.of(record(digest, clock.evidenceRef(), pairs)),
                Optional.of(record(digest, clock.evidenceRef(), partial)));
        when(rights.resolve(new MediaRightsConsentContracts.ResolutionRequest("tenant", "artifact", "version", digest,
                MediaRightsConsentContracts.Scope.PROCESSING, "capture"))).thenReturn(
                new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.ADMITTED,
                        Set.of(), List.of("test-attestation"), "test"));
        var authority = MediaCaptureSourceIndex.load(index, MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(index)),
                runtime, rights, sourceRights, ffprobe);
        assertThat(authority.resolve(certificate, scope).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.AUTHORIZED);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(com.ghatana.media.capture.v1.Decision.Status.REVOKED);
        assertThat(authority.resolve(certificate, scope.toBuilder().setVersion("other").build()).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.DENIED);
        assertThat(MediaCaptureSourceIndex.load(index, MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(index)),
                runtime, rights, sourceRights).resolve(certificate, scope).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.REVOKED);

        // V3 binds the session only after the canonical owner has created it. Every other
        // dimension remains pinned, and the live session and rights are checked on each read.
        var template = new java.util.LinkedHashMap<String, Object>(entry);
        template.remove("session");
        Path v3 = Files.write(directory.resolve("index-v3.json"), json.writeValueAsBytes(
                Map.of("schemaVersion", "media.capture.source-index.v3", "sources", List.of(template))));
        when(sourceRights.record("tenant", "artifact", "version"))
                .thenReturn(Optional.of(record(digest, clock.evidenceRef(), pairs)));
        var live = MediaCaptureSourceIndex.load(v3, MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(v3)),
                runtime, rights, sourceRights, ffprobe);
        var bound = live.resolve(certificate, scope);
        assertThat(bound.status()).isEqualTo(com.ghatana.media.capture.v1.Decision.Status.AUTHORIZED);
        assertThat(bound.source().scope()).isEqualTo(scope);
        assertThat(live.resolve(certificate, scope.toBuilder().setSession("unowned").build()).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.REVOKED);
        assertThat(live.resolve(certificate, scope.toBuilder().setWorkspace("other").build()).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.DENIED);
        assertThat(live.resolve(certificate, scope.toBuilder().clearSession().build()).status())
                .isEqualTo(com.ghatana.media.capture.v1.Decision.Status.DENIED);
    }

    private static MediaSourceRightsAdministration.SourceRecord record(String digest, String clockRef,
            Set<MediaSourceRightsAdministration.OperationPurposePair> pairs) {
        var now = java.time.Instant.now();
        var operations = pairs.stream().map(MediaSourceRightsAdministration.OperationPurposePair::operation)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return new MediaSourceRightsAdministration.SourceRecord("tenant", "artifact", "version", digest,
                "principal", "principal", MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                operations, Set.of("capture"), pairs,
                Set.of("local"), Set.of(ProviderDataRetention.NONE), clockRef, "test-provenance", "principal",
                now, now.plusSeconds(300), 0, null, "workspace", "");
    }

    private static byte[] run(String... command) throws Exception {
        var process = new ProcessBuilder(List.of(command)).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();
        return output;
    }
}
