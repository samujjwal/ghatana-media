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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises the actual generated service and interceptors with controlled speech and Shared responses. */
class MediaCanonicalSttGrpcBindingTest {
    @TempDir Path temporary;

    @Test void streamFailuresPreserveTypedDenialAndHideUnexpectedDetails() {
        var denied = MediaCanonicalSttGrpcBinding.streamFailure("frame",
                new MediaDevSpeechRuntime.SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "private source"));
        assertThat(denied.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        var mismatch = MediaCanonicalSttGrpcBinding.streamFailure("frame",
                MediaDevSpeechStream.bindingUnavailable());
        assertThat(mismatch.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(mismatch.getStatus().getDescription()).isEqualTo("STT_STREAM_SOURCE_MISMATCH");
        var unexpected = MediaCanonicalSttGrpcBinding.streamFailure("finish",
                new IllegalStateException("private source"));
        assertThat(unexpected.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(unexpected.getStatus().getDescription()).doesNotContain("private source");
    }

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
            when(runtime.artifact(tenant, principal,
                    com.ghatana.media.runtime.MediaArtifactVersionReference.from(artifact))).thenReturn(Optional.of(artifact));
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
            when(speechStream.acceptExternalFrame(eq(1L), eq(0L), any(), any())).thenReturn("partial");
            when(speechStream.finishExternal(any())).thenReturn("final");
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
            var localResults = success.get(5, TimeUnit.SECONDS);
            assertThat(localResults).extracting(Transcription::getText).containsExactly("partial", "final");
            assertThat(localResults).allMatch(result -> !result.getDurableResumeEnabled());
            when(speechStream.durableResumeEnabled()).thenReturn(true);
            var durableResults = call(channel, jwt, oidc, chunk, () -> {}).get(5, TimeUnit.SECONDS);
            assertThat(durableResults).allMatch(Transcription::getDurableResumeEnabled);
            assertThat(durableResults).extracting(Transcription::getAcceptedSequenceSnapshot).containsExactly(1L, 1L);
            assertThat(durableResults).extracting(Transcription::getRevision).containsExactly(1, 2);
            assertThat(durableResults.getLast().getFinality())
                    .isEqualTo(com.ghatana.stt.core.grpc.proto.StreamFinality.STREAM_FINALITY_ACKNOWLEDGED);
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
                var statusStub = unaryStub(remote, jwt, oidc);
                assertThat(statusStub.getStatus(com.ghatana.stt.core.grpc.proto.StatusRequest.getDefaultInstance())
                        .getState()).isEqualTo(com.ghatana.stt.core.grpc.proto.EngineState.ENGINE_STATE_ERROR);
                assertThat(statusStub.listModels(com.ghatana.stt.core.grpc.proto.ListModelsRequest.getDefaultInstance())
                        .getTotalCount()).isZero();
                assertThat(statusStub.healthCheck(com.ghatana.stt.core.grpc.proto.HealthCheckRequest.getDefaultInstance())
                        .getStatus()).isEqualTo(com.ghatana.stt.core.grpc.proto.HealthStatus.HEALTH_STATUS_UNHEALTHY);
                var load = com.ghatana.stt.core.grpc.proto.LoadModelRequest.getDefaultInstance();
                var unload = com.ghatana.stt.core.grpc.proto.UnloadModelRequest.getDefaultInstance();
                var adapt = com.ghatana.stt.core.grpc.proto.AdaptRequest.getDefaultInstance();
                assertRpcRefusal(() -> statusStub.loadModel(load), Status.Code.PERMISSION_DENIED, null);
                assertRpcRefusal(() -> statusStub.unloadModel(unload), Status.Code.PERMISSION_DENIED, null);
                assertRpcRefusal(() -> statusStub.adaptModel(adapt), Status.Code.PERMISSION_DENIED, null);
                var admin = unaryStub(remote, jwt(secret, principal, tenant, "av:admin"), oidc);
                assertRpcRefusal(() -> admin.loadModel(load), Status.Code.FAILED_PRECONDITION,
                        "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
                assertRpcRefusal(() -> admin.unloadModel(unload), Status.Code.FAILED_PRECONDITION,
                        "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
                assertRpcRefusal(() -> admin.adaptModel(adapt), Status.Code.FAILED_PRECONDITION,
                        "STT_ADAPTATION_NOT_ADMITTED");
                assertRpcRefusal(() -> statusStub.createProfile(com.ghatana.stt.core.grpc.proto.CreateProfileRequest
                        .getDefaultInstance()), Status.Code.FAILED_PRECONDITION, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
                assertRpcRefusal(() -> statusStub.getProfile(com.ghatana.stt.core.grpc.proto.GetProfileRequest
                        .getDefaultInstance()), Status.Code.FAILED_PRECONDITION, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
                assertRpcRefusal(() -> statusStub.updateProfile(com.ghatana.stt.core.grpc.proto.UpdateProfileRequest
                        .getDefaultInstance()), Status.Code.FAILED_PRECONDITION, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
                assertRpcRefusal(() -> unaryStub(remote, jwt, null).getProfile(
                        com.ghatana.stt.core.grpc.proto.GetProfileRequest.getDefaultInstance()),
                        Status.Code.UNAUTHENTICATED, null);
                var output = new MediaDevSpeechRuntime.SpeechOutput(artifact,
                        Map.of("model", Map.of("modelId", "test-model"), "rightsDecision", "test-rights"), false);
                var transcribed = new MediaDevSpeechRuntime.TranscriptionResult(output, output, "recognized", 1);
                when(speech.transcribe(any(), eq(tenant), eq(principal), any())).thenReturn(transcribed);
                var unary = com.ghatana.stt.core.grpc.proto.TranscribeRequest.newBuilder()
                        .setTenantId(tenant).setArtifactId("audio-1").setArtifactVersionId("av1_source")
                        .setWorkspaceId("workspace-1").setRequestId("request-1").setLanguage("en").build();
                var result = transcribe(remote, jwt, oidc, unary);
                assertThat(result.getText()).isEqualTo("recognized");
                assertThat(result.getTranscriptVersionId()).isEqualTo("av1_source");
                assertThat(result.getCaptionsVersionId()).isEqualTo("av1_source");
                assertThat(result.getConfidenceCalibration()).isEqualTo(
                        com.ghatana.stt.core.grpc.proto.ConfidenceCalibration.CONFIDENCE_CALIBRATION_UNCALIBRATED);
                verify(speech).requireCurrentTranscription(eq(tenant), eq(principal), any(), eq(transcribed));
                assertThat(unaryStatus(remote, jwt, oidc, unary.toBuilder().setWorkspaceId("other").build()))
                        .isEqualTo(Status.Code.PERMISSION_DENIED);
                assertThat(unaryStatus(remote, jwt, oidc, unary.toBuilder().clearArtifactVersionId().build()))
                        .isEqualTo(Status.Code.INVALID_ARGUMENT);
                assertThat(unaryStatus(remote, jwt, oidc, unary.toBuilder()
                        .setAudioData(ByteString.copyFromUtf8("untrusted")).build()))
                        .isEqualTo(Status.Code.INVALID_ARGUMENT);
                allowed.set(false);
                assertThat(unaryStatus(remote, jwt, oidc, unary)).isEqualTo(Status.Code.PERMISSION_DENIED);
                allowed.set(true);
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
            verify(speechStream, never()).finishExternal(any());
        } finally {
            if (channel != null) channel.shutdownNow();
            if (server != null) server.shutdownNow();
            if (previousSecret == null) System.clearProperty("AV_JWT_SECRET");
            else System.setProperty("AV_JWT_SECRET", previousSecret);
        }
    }

    private static void assertRpcRefusal(Runnable call, Status.Code code, String description) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class, failure -> {
            assertThat(failure.getStatus().getCode()).isEqualTo(code);
            if (description != null) assertThat(failure.getStatus().getDescription()).isEqualTo(description);
        });
    }

    private static String jwt(String secret, String principal, String tenant) throws Exception {
        return jwt(secret, principal, tenant, "av:user");
    }

    private static String jwt(String secret, String principal, String tenant, String role) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(principal).claim("tenantId", tenant)
                .claim("roles", List.of(role))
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

    private static com.ghatana.stt.core.grpc.proto.TranscribeResponse transcribe(
            ManagedChannel channel, String jwt, String oidc,
            com.ghatana.stt.core.grpc.proto.TranscribeRequest request) {
        return unaryStub(channel, jwt, oidc).transcribe(request);
    }

    private static STTServiceGrpc.STTServiceBlockingStub unaryStub(ManagedChannel channel, String jwt, String oidc) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        if (oidc != null) headers.put(Metadata.Key.of("x-media-oidc-authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + oidc);
        return STTServiceGrpc.newBlockingStub(ClientInterceptors.intercept(channel,
                MetadataUtils.newAttachHeadersInterceptor(headers)))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static Status.Code unaryStatus(ManagedChannel channel, String jwt, String oidc,
            com.ghatana.stt.core.grpc.proto.TranscribeRequest request) {
        try {
            transcribe(channel, jwt, oidc, request);
            throw new AssertionError("expected gRPC refusal");
        } catch (io.grpc.StatusRuntimeException failure) {
            return failure.getStatus().getCode();
        }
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
