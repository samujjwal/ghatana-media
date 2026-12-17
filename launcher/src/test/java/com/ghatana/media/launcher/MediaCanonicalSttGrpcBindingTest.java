package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.STTServiceGrpc;
import com.ghatana.stt.core.grpc.proto.Transcription;
import com.google.protobuf.ByteString;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises the actual generated service and interceptors with controlled speech and Shared responses. */
class MediaCanonicalSttGrpcBindingTest {
    @TempDir Path temporary;

    @Test void bindsVerifiedActorsAndRechecksSharedMembershipBeforeDisclosure() throws Exception {
        String previousSecret = System.getProperty("AV_JWT_SECRET");
        String secret = System.getenv("AV_JWT_SECRET");
        if (secret == null || secret.isBlank()) {
            secret = "test-only-canonical-stt-signing-secret-32";
            System.setProperty("AV_JWT_SECRET", secret);
        }
        Server server = null;
        ManagedChannel channel = null;
        try {
            var clock = new OidcTestSupport.TestClock();
            var key = OidcTestSupport.rsa("test-rsa");
            var config = OidcConfig.of(OidcTestSupport.ISSUER, OidcTestSupport.AUDIENCE, null);
            var verifier = new OidcAccessTokenVerifier(config,
                    new OidcJwksCache(config, new OidcTestSupport.FakeIdp(
                            OidcTestSupport.jwks(key.toPublicJWK())), clock), clock);
            String oidc = OidcTestSupport.signRs256(key, OidcTestSupport.claims(clock.instant())
                    .claim("realm_access", Map.of("roles", List.of("media:artifact:read", "media:artifact:create")))
                    .build());
            String principal = verifier.verifyToken(oidc).identity().principalId();
            String tenant = "tenant-a";
            var gateway = mock(IdentityContinuationGateway.class);
            var allowed = new AtomicBoolean(true);
            when(gateway.isEnabled()).thenReturn(true);
            when(gateway.resolveMembership(any(), eq(oidc), eq(tenant))).thenAnswer(call -> {
                AuthGatewayClient.WorkspaceMembershipResolveRequest request = call.getArgument(0);
                if (!allowed.get()) return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.DENIED, null, List.of(), null, null));
                return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.ALLOWED, "revision-1", request.requestedScopes(),
                        clock.instant(), clock.instant().plusSeconds(120)));
            });
            var runtime = mock(MediaRuntime.class);
            var runtimeConfig = mock(MediaRuntimeConfig.class);
            when(runtime.config()).thenReturn(runtimeConfig);
            when(runtimeConfig.profile()).thenReturn("dev");
            when(runtimeConfig.isolatedDevelopmentExecution()).thenReturn(true);
            var stream = mock(StreamSession.class);
            when(stream.streamKind()).thenReturn(StreamKind.AUDIO);
            when(stream.sourceRef()).thenReturn("artifact:audio-1@av1_source");
            when(stream.metadata()).thenReturn(Map.of(MediaDevWhisperStreamProvider.LANGUAGE_KEY, "en"));
            when(runtime.stream(tenant, principal, "stream-1")).thenReturn(Optional.of(stream));
            when(runtime.streamConnectionTokenMatches(tenant, "stream-1", "token")).thenReturn(true);
            var artifact = new MediaArtifact(tenant, principal, "audio-1", "av1_source", "source.wav",
                    "audio/wav", 100, "a".repeat(64), "object", "INTERNAL",
                    Instant.now(), Instant.now().plusSeconds(3600), Map.of());
            when(runtime.artifact(tenant, principal, "audio-1")).thenReturn(Optional.of(artifact));
            when(runtime.streamWorkspaceId(tenant, principal, "stream-1")).thenReturn(Optional.of("workspace-1"));
            when(runtime.artifactWorkspaceId(tenant, principal, "audio-1", "av1_source"))
                    .thenReturn(Optional.of("workspace-1"));
            var speech = mock(MediaDevSpeechRuntime.class);
            var speechStream = mock(MediaDevSpeechStream.class);
            var context = new AtomicReference<MediaDevProjectRenderRuntime.RegistrationContext>();
            when(speech.prepareStream(any(), eq(tenant), eq(principal), any(), eq("stream-1"), eq("token")))
                    .thenAnswer(call -> {
                        MediaDevProjectRenderRuntime.RegistrationContext current = call.getArgument(0);
                        current.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
                        context.set(current);
                        return speechStream;
                    });
            when(speechStream.sourceDigest()).thenReturn(artifact.sha256());
            when(speechStream.currentExternal()).thenAnswer(call -> {
                try {
                    context.get().authorize(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
                    context.get().authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
                    return true;
                } catch (RuntimeException denied) { return false; }
            });
            when(speechStream.acceptExternalFrame(eq(1L), eq(0L), any())).thenReturn("partial");
            when(speechStream.finishExternal()).thenReturn("final");
            var binding = new MediaCanonicalSttGrpcBinding(runtime, speech, verifier,
                    new MediaSharedWorkspaceMembership(gateway, clock));
            String name = InProcessServerBuilder.generateName();
            server = InProcessServerBuilder.forName(name).directExecutor()
                    .addService(binding.serviceDefinition()).build().start();
            channel = InProcessChannelBuilder.forName(name).directExecutor().build();
            String jwt = jwt(secret, principal, tenant);
            AudioChunk chunk = AudioChunk.newBuilder().setSessionId("stream-1").setSequence(1)
                    .setSequenceToken(ByteString.copyFromUtf8("token")).setSampleRate(16000)
                    .setTimestampMs(0).setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4})).build();
            var success = call(channel, jwt, oidc, chunk, () -> {});
            assertThat(success.get(5, TimeUnit.SECONDS)).extracting(Transcription::getText)
                    .containsExactly("partial", "final");
            Path cert = Path.of(getClass().getResource("/speech-grpc-tls/rotation-a-cert.pem").toURI());
            Path keyFixture = Path.of(getClass().getResource("/speech-grpc-tls/rotation-a-key.pem").toURI());
            Path tlsKey = Files.copy(keyFixture, temporary.resolve("server-key.pem"));
            Files.setPosixFilePermissions(tlsKey, PosixFilePermissions.fromString("rw-------"));
            Server network = MediaSpeechGrpcServer.start(0, cert, cert, tlsKey,
                    List.of(binding.serviceDefinition()));
            ManagedChannel remote = io.grpc.Grpc.newChannelBuilderForAddress("localhost", network.getPort(),
                    io.grpc.TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), tlsKey.toFile()).build()).build();
            try {
                assertThat(call(remote, jwt, oidc, chunk, () -> {}).get(10, TimeUnit.SECONDS))
                        .extracting(Transcription::getText).containsExactly("partial", "final");
                assertThat(status(call(remote, jwt, null, chunk, () -> {})))
                        .isEqualTo(Status.Code.UNAUTHENTICATED);
            } finally {
                remote.shutdownNow();
                network.shutdownNow();
                network.awaitTermination(5, TimeUnit.SECONDS);
            }
            var wrongActor = call(channel, jwt(secret, "other-principal", tenant), oidc, chunk, () -> {});
            assertThat(status(wrongActor)).isEqualTo(Status.Code.PERMISSION_DENIED);
            var wrongTenant = call(channel, jwt(secret, principal, "tenant-b"), oidc, chunk, () -> {});
            assertThat(status(wrongTenant)).isEqualTo(Status.Code.PERMISSION_DENIED);
            var noOidc = call(channel, jwt, null, chunk, () -> {});
            assertThat(status(noOidc)).isEqualTo(Status.Code.UNAUTHENTICATED);
            String limitedOidc = OidcTestSupport.signRs256(key, OidcTestSupport.claims(clock.instant())
                    .claim("realm_access", Map.of("roles", List.of("media:artifact:read"))).build());
            assertThat(status(call(channel, jwt, limitedOidc, chunk, () -> {})))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            when(speechStream.sourceDigest()).thenReturn("b".repeat(64));
            assertThat(status(call(channel, jwt, oidc, chunk, () -> {})))
                    .isEqualTo(Status.Code.FAILED_PRECONDITION);
            when(speechStream.sourceDigest()).thenReturn(artifact.sha256());
            clearInvocations(speechStream);
            var revoked = call(channel, jwt, oidc, chunk, () -> allowed.set(false));
            assertThat(status(revoked)).isEqualTo(Status.Code.PERMISSION_DENIED);
            verify(speechStream, never()).finishExternal();
        } finally {
            if (channel != null) channel.shutdownNow();
            if (server != null) server.shutdownNow();
            if (previousSecret == null) System.clearProperty("AV_JWT_SECRET");
            else System.setProperty("AV_JWT_SECRET", previousSecret);
        }
    }

    private static String jwt(String secret, String principal, String tenant) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(principal).claim("tenantId", tenant)
                .claim("roles", List.of("av:user"))
                .expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static CompletableFuture<List<Transcription>> call(ManagedChannel channel, String jwt, String oidc,
            AudioChunk chunk, Runnable afterPartial) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        if (oidc != null) headers.put(Metadata.Key.of("x-media-oidc-authorization",
                Metadata.ASCII_STRING_MARSHALLER), "Bearer " + oidc);
        var stub = STTServiceGrpc.newStub(ClientInterceptors.intercept(channel,
                MetadataUtils.newAttachHeadersInterceptor(headers)));
        var result = new CompletableFuture<List<Transcription>>();
        var values = new ArrayList<Transcription>();
        var request = stub.streamTranscribe(new StreamObserver<>() {
            public void onNext(Transcription value) {
                values.add(value);
                if (!value.getIsFinal()) afterPartial.run();
            }
            public void onError(Throwable failure) { result.completeExceptionally(failure); }
            public void onCompleted() { result.complete(List.copyOf(values)); }
        });
        request.onNext(chunk);
        request.onCompleted();
        return result;
    }

    private static Status.Code status(CompletableFuture<?> result) {
        try {
            result.get(5, TimeUnit.SECONDS);
            throw new AssertionError("expected gRPC refusal");
        } catch (java.util.concurrent.ExecutionException failure) {
            return Status.fromThrowable(failure.getCause()).getCode();
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
}
