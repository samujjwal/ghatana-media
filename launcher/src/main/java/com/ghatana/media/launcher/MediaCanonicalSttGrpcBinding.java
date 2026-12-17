package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.GrpcInterceptorChain;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.StreamFinality;
import com.ghatana.stt.core.grpc.proto.Transcription;
import com.ghatana.stt.grpc.CanonicalSttStreamGateway;
import com.ghatana.stt.grpc.CanonicalSttStreamObserver;
import com.ghatana.stt.core.grpc.proto.STTServiceGrpc;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;


import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Embeddable DEV-only STT service. This class opens no listener. The host must use a secure gRPC
 * transport and install the returned definition as a whole, including its authentication chain.
 * The additional x-media-oidc-authorization bearer is independently verified against Media's OIDC
 * configuration and must identify the same actor as the existing gRPC JWT interceptor.
 */
public final class MediaCanonicalSttGrpcBinding {
    private static final Metadata.Key<String> OIDC_BEARER =
            Metadata.Key.of("x-media-oidc-authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<MediaSecurityFilter.VerifiedOidcBearer> CREDENTIAL =
            Context.key("media.verified-oidc-stt");
    private final ServerServiceDefinition definition;

    public static MediaCanonicalSttGrpcBinding create(MediaRuntime runtime, MediaDevSpeechRuntime speech,
                                                       Map<String, String> environment, Clock clock) {
        if (!runtime.config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV STT requires the isolated development profile");
        }
        var verifier = OidcAccessTokenVerifier.fromEnvironment(environment, clock)
                .orElseThrow(() -> new IllegalStateException("canonical STT requires configured OIDC verification"));
        return new MediaCanonicalSttGrpcBinding(runtime, speech, verifier,
                new MediaSharedWorkspaceMembership(AuthGatewayClient.getInstance(), clock));
    }

    MediaCanonicalSttGrpcBinding(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            OidcAccessTokenVerifier verifier, MediaSharedWorkspaceMembership membership) {
        Objects.requireNonNull(runtime);
        if (!runtime.config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV STT requires the isolated development profile");
        }
        Objects.requireNonNull(speech);
        Objects.requireNonNull(verifier);
        Objects.requireNonNull(membership);
        var interceptors = new ArrayList<>(GrpcInterceptorChain.build());
        interceptors.add(oidcInterceptor(verifier));
        // The standalone STT engine has no admitted provider. This service exposes only the
        // canonical Media stream and never initializes that unrelated engine.
        var service = new STTServiceGrpc.STTServiceImplBase() {
            @Override public io.grpc.stub.StreamObserver<AudioChunk> streamTranscribe(
                    io.grpc.stub.StreamObserver<Transcription> response) {
                AtomicReference<BoundSession> bound = new AtomicReference<>();
                CanonicalSttStreamGateway gateway = (identity, streamId, token) -> {
                    BoundSession session = open(runtime, speech, verifier, membership, identity, streamId, token);
                    if (!bound.compareAndSet(null, session)) {
                        session.close();
                        throw Status.ALREADY_EXISTS.asRuntimeException();
                    }
                    return session;
                };
                return CanonicalSttStreamObserver.bind(response, gateway, source -> {
                    BoundSession session = bound.get();
                    return session != null && source.equals(session.source()) && session.current();
                });
            }
        };
        definition = ServerInterceptors.intercept(service, interceptors);
    }

    public ServerServiceDefinition serviceDefinition() { return definition; }

    static ServerInterceptor oidcInterceptor(OidcAccessTokenVerifier verifier) {
        return oidcInterceptor(verifier, Set.of(STTServiceGrpc.getStreamTranscribeMethod().getFullMethodName()));
    }

    /** Shared by the opt-in speech bindings. Only explicitly listed methods may use this credential. */
    static ServerInterceptor oidcInterceptor(OidcAccessTokenVerifier verifier, Set<String> methods) {
        Set<String> allowed = Set.copyOf(methods);
        return new ServerInterceptor() {
          @Override public <ReqT, RespT> io.grpc.ServerCall.Listener<ReqT> interceptCall(
                  io.grpc.ServerCall<ReqT, RespT> call, Metadata headers, io.grpc.ServerCallHandler<ReqT, RespT> next) {
            if (!allowed.contains(call.getMethodDescriptor().getFullMethodName())) {
                call.close(Status.PERMISSION_DENIED.withDescription("SPEECH_STREAM_ONLY"), new Metadata());
                return new io.grpc.ServerCall.Listener<>() { };
            }
            Iterable<String> supplied = headers.getAll(OIDC_BEARER);
            var iterator = supplied == null ? null : supplied.iterator();
            String header = iterator == null || !iterator.hasNext() ? null : iterator.next();
            if (header == null || iterator.hasNext() || !header.startsWith("Bearer ")) {
                call.close(Status.UNAUTHENTICATED.withDescription("OIDC_BEARER_REQUIRED"), new Metadata());
                return new io.grpc.ServerCall.Listener<>() { };
            }
            var credential = MediaSecurityFilter.verifyGrpcOidcBearer(header.substring(7), verifier);
            if (credential == null) {
                call.close(Status.PERMISSION_DENIED.withDescription("OIDC_BEARER_NOT_ADMITTED"), new Metadata());
                return new io.grpc.ServerCall.Listener<>() { };
            }
            return Contexts.interceptCall(Context.current().withValue(CREDENTIAL, credential), call, headers, next);
          }
        };
    }

    static MediaSecurityFilter.VerifiedOidcBearer verifiedCredential(JwtServerInterceptor.VerifiedIdentity identity) {
        var credential = CREDENTIAL.get();
        if (identity == null || credential == null || !identity.tenantId().equals(credential.identity().tenantId())
                || !identity.subject().equals(credential.identity().principalId())) {
            throw Status.PERMISSION_DENIED.asRuntimeException();
        }
        return credential;
    }

    static MediaDevProjectRenderRuntime.RegistrationContext registrationContext(
            MediaSecurityFilter.VerifiedOidcBearer credential, OidcAccessTokenVerifier verifier,
            MediaSharedWorkspaceMembership membership, String workspace, String requestId) {
        String tenant = credential.identity().tenantId(), principal = credential.identity().principalId();
        return new MediaDevProjectRenderRuntime.RegistrationContext(
                credential.identity().toAuthenticatedPrincipal(), workspace, requestId, scope -> {
                    var current = MediaSecurityFilter.verifyGrpcOidcBearer(credential.token(), verifier);
                    if (current == null || !current.identity().tenantId().equals(tenant)
                            || !current.identity().principalId().equals(principal)
                            || !Objects.equals(current.identityEpoch(), credential.identityEpoch())) {
                        throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
                    }
                    var result = membership.resolveCurrentSelectedWorkspaceResult(current, workspace, scope, null);
                    if (result instanceof MediaSharedWorkspaceMembership.DirectResolutionDenied) {
                        throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
                    }
                    if (!(result instanceof MediaSharedWorkspaceMembership.DirectResolutionAllowed allowed)
                            || !allowed.membership().consumeForOperation(current.identity(), workspace,
                                    current.identityEpoch(), scope)) {
                        throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
                    }
                    var grant = allowed.membership();
                    return new MediaDevProjectRenderRuntime.RegistrationAuthority(tenant, principal, workspace, scope,
                            MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.SHARED_MEMBERSHIP,
                            grant.membershipRevision(), grant.identityEpoch(), grant.checkedAt(), grant.membershipExpiresAt());
                });
    }

    private interface BoundSession extends CanonicalSttStreamGateway.Session {
        boolean current();
    }

    private static BoundSession open(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            OidcAccessTokenVerifier verifier, MediaSharedWorkspaceMembership membership,
            JwtServerInterceptor.VerifiedIdentity identity, String streamId, byte[] tokenBytes) {
        var credential = verifiedCredential(identity);
        String token = new String(tokenBytes, StandardCharsets.US_ASCII);
        if (!Arrays.equals(tokenBytes, token.getBytes(StandardCharsets.US_ASCII))
                || !token.matches("[A-Za-z0-9._~-]{1,512}")) throw Status.INVALID_ARGUMENT.asRuntimeException();
        String tenant = identity.tenantId(), principal = identity.subject();
        var stream = runtime.stream(tenant, principal, streamId).orElseThrow(() ->
                Status.FAILED_PRECONDITION.asRuntimeException());
        if (stream.streamKind() != StreamKind.AUDIO || !runtime.streamConnectionTokenMatches(tenant, streamId, token)
                || stream.sourceRef() == null || !stream.sourceRef().startsWith("artifact:")) {
            throw Status.PERMISSION_DENIED.asRuntimeException();
        }
        int split = stream.sourceRef().lastIndexOf('@');
        if (split <= "artifact:".length() || split == stream.sourceRef().length() - 1) {
            throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        String artifactId = stream.sourceRef().substring("artifact:".length(), split);
        String versionId = stream.sourceRef().substring(split + 1);
        var artifact = runtime.artifact(tenant, principal, artifactId)
                .filter(value -> value.versionId().equals(versionId)).orElseThrow(() ->
                        Status.FAILED_PRECONDITION.asRuntimeException());
        String workspace = runtime.streamWorkspaceId(tenant, principal, streamId)
                .orElseThrow(() -> Status.FAILED_PRECONDITION.asRuntimeException());
        if (!runtime.artifactWorkspaceId(tenant, principal, artifactId, versionId).filter(workspace::equals).isPresent()) {
            throw Status.PERMISSION_DENIED.asRuntimeException();
        }
        Object language = stream.metadata().get(MediaDevWhisperStreamProvider.LANGUAGE_KEY);
        if (!(language instanceof String tag)) throw Status.FAILED_PRECONDITION.asRuntimeException();
        String requestId = MediaDevSpeechStream.requestId(tenant, principal, streamId, artifactId, versionId);
        var context = registrationContext(credential, verifier, membership, workspace, requestId);
        var request = new MediaDevSpeechRuntime.TranscribeRequest(requestId, artifactId, versionId, tag);
        MediaDevSpeechStream speechStream = speech.prepareStream(context, tenant, principal, request, streamId, token);
        if (!artifact.sha256().equals(speechStream.sourceDigest())) {
            speechStream.disposeExternal();
            throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        var source = new CanonicalSttStreamGateway.Source(artifactId, versionId, artifact.sha256());
        return new BoundSession() {
            private long accepted;
            private boolean terminal;
            private boolean closed;
            @Override public CanonicalSttStreamGateway.Source source() { return source; }
            @Override public boolean current() { return !closed && speechStream.currentExternal(); }
            @Override public Transcription accept(AudioChunk chunk) {
                if (terminal || !streamId.equals(chunk.getSessionId()) || chunk.getSequence() != accepted + 1) {
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
                }
                String partial = speechStream.acceptExternalFrame(chunk.getSequence(), chunk.getTimestampMs(),
                        chunk.getAudioData().toByteArray());
                accepted++;
                return partial == null ? null : Transcription.newBuilder().setText(partial).setSessionId(streamId)
                        .setAcceptedSequenceSnapshot(accepted).setRevision(Math.toIntExact(accepted)).build();
            }
            @Override public Transcription finish() {
                if (terminal) throw Status.FAILED_PRECONDITION.asRuntimeException();
                terminal = true;
                String text = speechStream.finishExternal();
                return Transcription.newBuilder().setText(text).setIsFinal(true).setSessionId(streamId)
                        .setAcceptedSequenceSnapshot(accepted).setRevision(Math.toIntExact(accepted + 1))
                        .setFinality(StreamFinality.STREAM_FINALITY_ACKNOWLEDGED).build();
            }
            @Override public void close() { terminal = true; closed = true; speechStream.disposeExternal(); }
        };
    }
}
