package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

class MediaCaptureSourceIndexTest {
    @TempDir Path directory;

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

    @Test void canonicalSourceRightsAndConsentAreRecheckedForTheExactArtifact() throws Exception {
        byte[] peer = "test-peer".getBytes(StandardCharsets.UTF_8);
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(peer);
        Path source = Files.write(directory.resolve("source.pcm"), new byte[]{1, 2, 3, 4});
        String digest = hash(Files.readAllBytes(source));
        Path index = Files.writeString(directory.resolve("index.json"), """
                {"schemaVersion":"media.capture.source-index.v1","sources":[{
                  "peerSha256":"%s","tenant":"tenant","principal":"principal","workspace":"workspace",
                  "session":"session","purpose":"capture","source":"artifact","version":"version",
                  "clockEpoch":"clock","kind":"AUDIO","sequenceStart":0,"firstCursor":10,
                  "file":"%s","fileSha256":"%s","sealed":true,
                  "frames":[{"offset":0,"length":4,"sha256":"%s","transportMillis":0}]
                }]}
                """.formatted(hash(peer), source, digest, digest));
        Scope scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch("clock").setKind(Scope.Kind.AUDIO).setSequenceStart(0).build();
        var runtime = mock(MediaRuntime.class);
        var session = mock(StreamSession.class);
        var artifact = mock(MediaArtifact.class);
        var rights = mock(MediaRightsConsentContracts.RightsConsentResolver.class);
        when(runtime.stream("tenant", "principal", "session")).thenReturn(Optional.of(session));
        when(session.metadata()).thenReturn(Map.of("capture.grpc.versionDigest", hash("version".getBytes(StandardCharsets.UTF_8)),
                "governance.purpose", "capture"));
        when(session.sourceRef()).thenReturn("artifact");
        when(session.clockDomainRef()).thenReturn("clock");
        when(runtime.streamWorkspaceId("tenant", "principal", "session")).thenReturn(Optional.of("workspace"));
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(true);
        when(runtime.artifact("tenant", "principal", new MediaArtifactVersionReference("artifact", "version")))
                .thenReturn(Optional.of(artifact));
        when(artifact.artifactId()).thenReturn("artifact");
        when(artifact.versionId()).thenReturn("version");
        when(artifact.sha256()).thenReturn(digest);
        var request = new MediaRightsConsentContracts.ResolutionRequest("tenant", "artifact", "version", digest,
                MediaRightsConsentContracts.Scope.PROCESSING, "capture");
        when(rights.resolve(request)).thenReturn(
                new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.ADMITTED,
                        Set.of(), List.of("test-attestation"), "test"));
        var authority = MediaCaptureSourceIndex.load(index, hash(Files.readAllBytes(index)), runtime, rights);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.AUTHORIZED);
        verify(rights).resolve(request);
        when(rights.resolve(request)).thenReturn(
                new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.REVOKED,
                        Set.of(), List.of(), "test"));
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
        when(runtime.captureSourceConsentAllowed(session)).thenReturn(false);
        assertThat(authority.resolve(certificate, scope).status()).isEqualTo(Decision.Status.REVOKED);
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String hashUnchecked(byte[] bytes) {
        try { return hash(bytes); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
