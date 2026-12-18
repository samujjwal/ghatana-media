package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Acquired;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Key;
import com.ghatana.media.runtime.InMemoryMediaRequestLedger;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.tts.core.grpc.proto.AudioChunk;
import com.ghatana.tts.core.grpc.proto.SynthesizeRequest;
import com.ghatana.tts.core.grpc.proto.TTSServiceGrpc;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The real generated gRPC service, authentication chain, PCM stream and request ledger. */
class MediaCanonicalTtsGrpcBindingTest {
    @TempDir Path temporary;

    @Test void distinguishesUnavailableWorkspaceAuthorityFromUnknownSynthesisOutcome() {
        var unavailable = (io.grpc.StatusRuntimeException) MediaCanonicalTtsGrpcBinding.status(
                new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException());
        assertThat(unavailable.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(unavailable.getStatus().getDescription()).isEqualTo("WORKSPACE_AUTHORITY_UNAVAILABLE");
        var denied = (io.grpc.StatusRuntimeException) MediaCanonicalTtsGrpcBinding.status(
                new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException());
        assertThat(denied.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        var unknown = (io.grpc.StatusRuntimeException) MediaCanonicalTtsGrpcBinding.status(
                new IllegalStateException());
        assertThat(unknown.getStatus().getDescription()).isEqualTo("TTS_OUTCOME_UNKNOWN");
    }

    @Test void bindsCurrentIdentityAndReplaysWithoutRedispatch() throws Exception {
        String previousSecret = System.getProperty("AV_JWT_SECRET");
        String secret = System.getenv("AV_JWT_SECRET");
        if (secret == null || secret.isBlank()) {
            secret = "test-only-canonical-tts-signing-secret-32";
            System.setProperty("AV_JWT_SECRET", secret);
        }
        Server server = null;
        ManagedChannel channel = null;
        var backing = new InMemoryMediaRequestLedger();
        try (var ledger = new MediaDevRequestLedger(backing, Duration.ofMinutes(15), Duration.ZERO, false)) {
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
            when(runtimeConfig.isolatedDevelopmentExecution()).thenReturn(true);
            var selections = mock(com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore.class);
            when(selections.selectedWorkspace(any())).thenReturn(Optional.of("workspace-1"));
            short[] samples = new short[MediaDevSpeechSynthesisStream.CHUNK_SAMPLES + 10];
            for (int i = 0; i < samples.length; i++) samples[i] = (short) i;
            byte[] wav = PcmWav.encode(new PcmWav.Pcm(samples, 24_000));
            String digest = MediaDevProjectRenderRuntime.sha256Hex(wav);
            var artifact = new MediaArtifact(tenant, principal, "audio-1", "av1_audio", "out.wav",
                    "audio/wav", wav.length, digest, "object", "INTERNAL", Instant.now(),
                    Instant.now().plusSeconds(3600), Map.of());
            when(runtime.artifact(tenant, principal,
                    com.ghatana.media.runtime.MediaArtifactVersionReference.from(artifact))).thenReturn(Optional.of(artifact));
            when(runtime.copyArtifactContent(eq(tenant), eq(principal), eq("audio-1"), eq(artifact.version()), any(), anyLong()))
                    .thenAnswer(call -> {
                        ((java.io.OutputStream) call.getArgument(4)).write(wav);
                        return Optional.of(new ArtifactContentReadReceipt(artifact.version(), digest, wav.length));
                    });
            var speech = mock(MediaDevSpeechRuntime.class);
            assertThatThrownBy(() -> new MediaCanonicalTtsGrpcBinding(runtime, speech, selections, verifier,
                    new MediaSharedWorkspaceMembership(gateway, clock)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("durable request ledger");
            when(speech.hasDurableRequestLedger()).thenReturn(true);
            var dispatches = new AtomicInteger();
            when(speech.synthesize(any(), eq(tenant), eq(principal), any(), anyBoolean(),
                    any(com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken.class))).thenAnswer(call -> {
                MediaDevSpeechRuntime.SynthesizeRequest request = call.getArgument(3);
                boolean replayOnly = call.getArgument(4);
                String fingerprint = MediaDevRequestLedger.fingerprint("test", request.toString());
                var lineage = Map.<String, Object>of("audio", Map.of("sampleRate", 24_000, "channels", 1,
                        "bitsPerSample", 16, "durationMillis", samples.length * 1000 / 24_000));
                java.util.function.Function<List<OutputRef>, MediaDevSpeechRuntime.SpeechOutput> replay =
                        refs -> new MediaDevSpeechRuntime.SpeechOutput(artifact, lineage, true);
                java.util.function.Supplier<RuntimeException> mismatch =
                        () -> new MediaDevSpeechRuntime.SpeechRequestReusedException(null);
                if (replayOnly) return ledger.replayOnly(tenant, principal, MediaDevSpeechRuntime.LANE_SYNTHESIZE,
                        request.requestId(), fingerprint, replay, mismatch);
                return ledger.run(tenant, principal, MediaDevSpeechRuntime.LANE_SYNTHESIZE, request.requestId(), fingerprint,
                        replay, () -> {
                            dispatches.incrementAndGet();
                            return new MediaDevSpeechRuntime.SpeechOutput(artifact, lineage, false);
                        }, result -> List.of(new OutputRef("audio", "audio-1", "av1_audio")), mismatch);
            });
            when(speech.prepareSynthesisStream(any(), eq(tenant), eq(principal), any(), anyBoolean()))
                    .thenAnswer(call -> {
                        MediaDevProjectRenderRuntime.RegistrationContext context = call.getArgument(0);
                        MediaDevSpeechRuntime.SynthesizeRequest request = call.getArgument(3);
                        boolean replayOnly = call.getArgument(4);
                        return MediaDevSpeechSynthesisStream.prepare(runtime, speech, context, tenant, principal,
                                request, replayOnly, com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken.NEVER,
                                () -> context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE),
                                result -> {});
                    });
            var binding = new MediaCanonicalTtsGrpcBinding(runtime, speech, selections, verifier,
                    new MediaSharedWorkspaceMembership(gateway, clock));
            String name = InProcessServerBuilder.generateName();
            server = InProcessServerBuilder.forName(name).directExecutor()
                    .addService(binding.serviceDefinition()).build().start();
            channel = InProcessChannelBuilder.forName(name).directExecutor().build();
            String jwt = jwt(secret, principal, tenant);
            var request = SynthesizeRequest.newBuilder().setRequestId("request-1").setWorkspaceId("workspace-1")
                    .setTenantId(tenant).setVoiceId("af_heart").setText("A lawful stock voice.").build();
            var first = call(channel, jwt, oidc, request, false, () -> {}).get(5, TimeUnit.SECONDS);
            assertThat(first).hasSize(3);
            assertThat(first.get(0).getSequence()).isZero();
            assertThat(first.get(0).getSampleOffset()).isZero();
            assertThat(first.get(0).getAudioData().size()).isEqualTo(MediaDevSpeechSynthesisStream.CHUNK_SAMPLES * 2);
            assertThat(first.get(1).getSequence()).isEqualTo(1);
            assertThat(first.get(1).getSampleOffset()).isEqualTo(MediaDevSpeechSynthesisStream.CHUNK_SAMPLES);
            var receipt = first.getLast();
            assertThat(receipt.getIsFinal()).isTrue();
            assertThat(receipt.getAudioData().isEmpty()).isTrue();
            assertThat(receipt.getArtifactId()).isEqualTo("audio-1");
            assertThat(receipt.getArtifactVersionId()).isEqualTo("av1_audio");
            assertThat(receipt.getSha256()).isEqualTo(digest);
            assertThat(receipt.getSampleCount()).isEqualTo(samples.length);
            assertThat(receipt.getReplayed()).isFalse();
            var replay = call(channel, jwt, oidc, request, true, () -> {}).get(5, TimeUnit.SECONDS);
            assertThat(replay.getLast().getReplayed()).isTrue();
            assertThat(replay.getFirst().getAudioData()).isEqualTo(first.getFirst().getAudioData());
            assertThat(dispatches).hasValue(1);
            // Exercise the same authenticated binding through the real mTLS transport as well.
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
                var networkReplay = call(remote, jwt, oidc, request, true, () -> {}).get(10, TimeUnit.SECONDS);
                assertThat(networkReplay.getFirst().getAudioData()).isEqualTo(first.getFirst().getAudioData());
                assertThat(networkReplay.getLast().getSha256()).isEqualTo(digest);
                assertThat(networkReplay.getLast().getReplayed()).isTrue();
                assertThat(status(call(remote, jwt, null, request, true, () -> {})))
                        .isEqualTo(Status.Code.UNAUTHENTICATED);
                assertThat(dispatches).hasValue(1);
            } finally {
                remote.shutdownNow();
                network.shutdownNow();
                network.awaitTermination(5, TimeUnit.SECONDS);
            }
            assertThat(status(call(channel, jwt, oidc, request.toBuilder().setText("different").build(), true, () -> {})))
                    .isEqualTo(Status.Code.ALREADY_EXISTS);
            assertThat(status(call(channel, jwt, oidc, request.toBuilder().setRequestId("unknown").build(), true, () -> {})))
                    .isEqualTo(Status.Code.UNAVAILABLE);
            var uncertain = request.toBuilder().setRequestId("uncertain").build();
            var uncertainRequest = new MediaDevSpeechRuntime.SynthesizeRequest("uncertain", uncertain.getText(),
                    uncertain.getVoiceId(), 1, null, null, null);
            var keyForUnknown = new Key(tenant, principal, MediaDevSpeechRuntime.LANE_SYNTHESIZE, "uncertain");
            var claim = (Acquired) backing.claim(keyForUnknown,
                    MediaDevRequestLedger.fingerprint("test", uncertainRequest.toString()), "test-owner", Duration.ofMinutes(1));
            assertThat(backing.markUnknown(keyForUnknown, claim.fence())).isTrue();
            assertThat(status(call(channel, jwt, oidc, uncertain, true, () -> {}))).isEqualTo(Status.Code.UNAVAILABLE);
            assertThat(status(call(channel, jwt, oidc, uncertain, false, () -> {}))).isEqualTo(Status.Code.UNAVAILABLE);
            assertThat(status(call(channel, jwt, oidc, request.toBuilder().clearRequestId().build(), false, () -> {})))
                    .isEqualTo(Status.Code.INVALID_ARGUMENT);
            assertThat(status(call(channel, jwt, oidc, request.toBuilder().setWorkspaceId("workspace-2").build(), false, () -> {})))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(status(call(channel, jwt, oidc, request.toBuilder().setTenantId("tenant-b").build(), false, () -> {})))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(status(call(channel, jwt(secret, "other-principal", tenant), oidc, request, false, () -> {})))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(status(call(channel, jwt, null, request, false, () -> {}))).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(status(call(channel, jwt, oidc, request, true, () -> allowed.set(false))))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(dispatches).hasValue(1);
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

    private static CompletableFuture<List<AudioChunk>> call(ManagedChannel channel, String jwt, String oidc,
            SynthesizeRequest request, boolean recovery, Runnable afterFirst) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        if (oidc != null) headers.put(Metadata.Key.of("x-media-oidc-authorization",
                Metadata.ASCII_STRING_MARSHALLER), "Bearer " + oidc);
        var stub = TTSServiceGrpc.newStub(ClientInterceptors.intercept(channel,
                MetadataUtils.newAttachHeadersInterceptor(headers)));
        var result = new CompletableFuture<List<AudioChunk>>();
        var values = new ArrayList<AudioChunk>();
        var observer = new StreamObserver<AudioChunk>() {
            public void onNext(AudioChunk value) {
                values.add(value);
                if (values.size() == 1) afterFirst.run();
            }
            public void onError(Throwable failure) { result.completeExceptionally(failure); }
            public void onCompleted() { result.complete(List.copyOf(values)); }
        };
        if (recovery) stub.recoverStreamSynthesis(request, observer);
        else stub.streamSynthesize(request, observer);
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
