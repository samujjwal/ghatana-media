package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.GrpcInterceptorChain;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.TranscribeResponse;
import com.ghatana.stt.core.grpc.proto.ConfidenceCalibration;
import com.ghatana.stt.core.grpc.proto.StatusRequest;
import com.ghatana.stt.core.grpc.proto.StatusResponse;
import com.ghatana.stt.core.grpc.proto.EngineState;
import com.ghatana.stt.core.grpc.proto.ListModelsRequest;
import com.ghatana.stt.core.grpc.proto.ListModelsResponse;
import com.ghatana.stt.core.grpc.proto.ModelInfo;
import com.ghatana.stt.core.grpc.proto.HealthCheckRequest;
import com.ghatana.stt.core.grpc.proto.HealthCheckResponse;
import com.ghatana.stt.core.grpc.proto.HealthStatus;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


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
    private static final Logger LOG = LoggerFactory.getLogger(MediaCanonicalSttGrpcBinding.class);
    private static final Metadata.Key<String> OIDC_BEARER =
            Metadata.Key.of("x-media-oidc-authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<MediaSecurityFilter.VerifiedOidcBearer> CREDENTIAL =
            Context.key("media.verified-oidc-stt");
    private final ServerServiceDefinition definition;

    public static MediaCanonicalSttGrpcBinding create(MediaRuntime runtime, MediaDevSpeechRuntime speech,
                                                       Map<String, String> environment, Clock clock) {
        return create(runtime, speech, null, environment, clock);
    }

    public static MediaCanonicalSttGrpcBinding create(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            MediaDevCaptionRuntime captions, Map<String, String> environment, Clock clock) {
        if (!runtime.config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV STT requires the isolated development profile");
        }
        var verifier = OidcAccessTokenVerifier.fromEnvironment(environment, clock)
                .orElseThrow(() -> new IllegalStateException("canonical STT requires configured OIDC verification"));
        return new MediaCanonicalSttGrpcBinding(runtime, speech, captions, verifier,
                new MediaSharedWorkspaceMembership(AuthGatewayClient.getInstance(), clock));
    }

    MediaCanonicalSttGrpcBinding(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            OidcAccessTokenVerifier verifier, MediaSharedWorkspaceMembership membership) {
        this(runtime, speech, null, verifier, membership);
    }

    MediaCanonicalSttGrpcBinding(MediaRuntime runtime, MediaDevSpeechRuntime speech, MediaDevCaptionRuntime captions,
            OidcAccessTokenVerifier verifier, MediaSharedWorkspaceMembership membership) {
        Objects.requireNonNull(runtime);
        if (!runtime.config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV STT requires the isolated development profile");
        }
        Objects.requireNonNull(speech);
        Objects.requireNonNull(verifier);
        Objects.requireNonNull(membership);
        var interceptors = new ArrayList<>(GrpcInterceptorChain.build());
        interceptors.add(oidcInterceptor(verifier, Set.of(
                STTServiceGrpc.getStreamTranscribeMethod().getFullMethodName(),
                STTServiceGrpc.getTranscribeMethod().getFullMethodName(),
                STTServiceGrpc.getSubmitCorrectionMethod().getFullMethodName(),
                STTServiceGrpc.getGetStatusMethod().getFullMethodName(),
                STTServiceGrpc.getListModelsMethod().getFullMethodName(),
                STTServiceGrpc.getHealthCheckMethod().getFullMethodName(),
                STTServiceGrpc.getLoadModelMethod().getFullMethodName(),
                STTServiceGrpc.getUnloadModelMethod().getFullMethodName(),
                STTServiceGrpc.getAdaptModelMethod().getFullMethodName(),
                STTServiceGrpc.getCreateProfileMethod().getFullMethodName(),
                STTServiceGrpc.getGetProfileMethod().getFullMethodName(),
                STTServiceGrpc.getUpdateProfileMethod().getFullMethodName())));
        // The standalone STT engine has no admitted provider. These methods use the canonical
        // Media source, rights, workspace and durable request ledger instead.
        var service = new STTServiceGrpc.STTServiceImplBase() {
            private final long started = System.nanoTime();

            // This provider runs a pinned CLI per request. It has no mutable resident model,
            // admitted adaptation provider, or speaker-identity authority.
            private void refuseProtected(io.grpc.stub.StreamObserver<?> response, String code) {
                try {
                    verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    response.onError(Status.FAILED_PRECONDITION.withDescription(code).asRuntimeException());
                } catch (RuntimeException failure) {
                    response.onError(transcriptionStatus(failure));
                }
            }

            @Override public void loadModel(com.ghatana.stt.core.grpc.proto.LoadModelRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.LoadModelResponse> response) {
                refuseProtected(response, "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
            }

            @Override public void unloadModel(com.ghatana.stt.core.grpc.proto.UnloadModelRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.UnloadModelResponse> response) {
                refuseProtected(response, "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
            }

            @Override public void adaptModel(com.ghatana.stt.core.grpc.proto.AdaptRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.AdaptResponse> response) {
                refuseProtected(response, "STT_ADAPTATION_NOT_ADMITTED");
            }

            @Override public void createProfile(com.ghatana.stt.core.grpc.proto.CreateProfileRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.ProfileResponse> response) {
                refuseProtected(response, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
            }

            @Override public void getProfile(com.ghatana.stt.core.grpc.proto.GetProfileRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.ProfileResponse> response) {
                refuseProtected(response, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
            }

            @Override public void updateProfile(com.ghatana.stt.core.grpc.proto.UpdateProfileRequest request,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.ProfileResponse> response) {
                refuseProtected(response, "STT_SPEAKER_PROFILE_NOT_ADMITTED");
            }

            @Override public void getStatus(StatusRequest request, io.grpc.stub.StreamObserver<StatusResponse> response) {
                try {
                    verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    if (request.getIncludeMetrics() && !request.getAllowPartialMetrics()) {
                        throw Status.UNIMPLEMENTED.withDescription("STT_METRICS_UNAVAILABLE").asRuntimeException();
                    }
                    var result = StatusResponse.newBuilder().setState(speechReady(speech)
                            ? EngineState.ENGINE_STATE_READY : EngineState.ENGINE_STATE_ERROR);
                    // The CLI runs per request. No resident model or synthetic engine metrics are reported.
                    if (request.getIncludeModelInfo()) modelInfo(speech).ifPresent(result::addAvailableModels);
                    response.onNext(result.build());
                    response.onCompleted();
                } catch (RuntimeException failure) { response.onError(transcriptionStatus(failure)); }
            }

            @Override public void listModels(ListModelsRequest request,
                    io.grpc.stub.StreamObserver<ListModelsResponse> response) {
                try {
                    verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    String language = request.getLanguageFilter();
                    if (!language.isEmpty() && !language.matches("[a-z]{2,3}")) {
                        throw Status.INVALID_ARGUMENT.withDescription("INVALID_LANGUAGE_FILTER").asRuntimeException();
                    }
                    var result = ListModelsResponse.newBuilder();
                    var model = modelInfo(speech).filter(info -> language.isEmpty() || info.getLanguagesList().contains(language));
                    result.setTotalCount(model.isPresent() ? 1 : 0).setLoadedCount(0);
                    if (!request.getIncludeLoadedOnly()) model.ifPresent(result::addModels);
                    response.onNext(result.build());
                    response.onCompleted();
                } catch (RuntimeException failure) { response.onError(transcriptionStatus(failure)); }
            }

            @Override public void healthCheck(HealthCheckRequest request,
                    io.grpc.stub.StreamObserver<HealthCheckResponse> response) {
                try {
                    verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    boolean ready = speechReady(speech);
                    var result = HealthCheckResponse.newBuilder()
                            .setStatus(ready ? HealthStatus.HEALTH_STATUS_HEALTHY : HealthStatus.HEALTH_STATUS_UNHEALTHY)
                            .setMessage(ready ? "DEV local speech provider ready" : "DEV local speech provider unavailable")
                            .setUptimeMs((System.nanoTime() - started) / 1_000_000);
                    response.onNext(result.build());
                    response.onCompleted();
                } catch (RuntimeException failure) { response.onError(transcriptionStatus(failure)); }
            }

            @Override public void transcribe(com.ghatana.stt.core.grpc.proto.TranscribeRequest wire,
                    io.grpc.stub.StreamObserver<TranscribeResponse> response) {
                try {
                    var credential = verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    String tenant = credential.identity().tenantId(), principal = credential.identity().principalId();
                    if (!tenant.equals(wire.getTenantId())) throw Status.PERMISSION_DENIED.asRuntimeException();
                    var request = transcriptionRequest(wire);
                    var source = runtime.artifact(tenant, principal, new MediaArtifactVersionReference(
                            request.artifactId(), request.artifactVersionId()))
                            .orElseThrow(() -> Status.NOT_FOUND.withDescription("SOURCE_VERSION_UNAVAILABLE").asRuntimeException());
                    String workspace = runtime.artifactWorkspaceId(tenant, principal, source.artifactId(), source.versionId())
                            .orElseThrow(() -> Status.FAILED_PRECONDITION.withDescription("SOURCE_WORKSPACE_UNAVAILABLE").asRuntimeException());
                    if (!workspace.equals(wire.getWorkspaceId())) {
                        throw Status.PERMISSION_DENIED.withDescription("SOURCE_WORKSPACE_MISMATCH").asRuntimeException();
                    }
                    var context = registrationContext(credential, verifier, membership, workspace, request.requestId());
                    context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
                    if (Context.current().isCancelled()) throw Status.CANCELLED.asRuntimeException();
                    long started = System.nanoTime();
                    var result = speech.transcribe(context, tenant, principal, request);
                    speech.requireCurrentTranscription(tenant, principal, request, result);
                    context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
                    if (Context.current().isCancelled()) throw Status.CANCELLED.asRuntimeException();
                    var transcript = result.transcript().artifact();
                    var captions = result.captions().artifact();
                    var model = result.transcript().lineage().get("model");
                    String modelId = model instanceof Map<?, ?> fields ? String.valueOf(fields.get("modelId")) : "";
                    response.onNext(TranscribeResponse.newBuilder().setText(result.text()).setLanguage(request.language())
                            .setModelUsed(modelId).setProcessingTimeMs((System.nanoTime() - started) / 1_000_000)
                            .setConfidenceCalibration(ConfidenceCalibration.CONFIDENCE_CALIBRATION_UNCALIBRATED)
                            .setTranscriptArtifactId(transcript.artifactId()).setTranscriptVersionId(transcript.versionId())
                            .setCaptionsArtifactId(captions.artifactId()).setCaptionsVersionId(captions.versionId()).build());
                    response.onCompleted();
                } catch (RuntimeException failure) {
                    response.onError(transcriptionStatus(failure));
                }
            }

            @Override public void submitCorrection(com.ghatana.stt.core.grpc.proto.CorrectionRequest wire,
                    io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.CorrectionResponse> response) {
                try {
                    var credential = verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    String tenant = credential.identity().tenantId(), principal = credential.identity().principalId();
                    if (!tenant.equals(wire.getTenantId())) throw Status.PERMISSION_DENIED.asRuntimeException();
                    if (captions == null || !wire.getTextOnlyRevision()) {
                        throw Status.FAILED_PRECONDITION.withDescription("STT_CORRECTION_NOT_ADMITTED").asRuntimeException();
                    }
                    if (wire.getExpectedParentRevision() != 0 || !wire.getProfileId().isEmpty()
                            || !wire.getContextId().isEmpty() || !wire.getAudioFeatures().isEmpty()
                            || !correctionId(wire.getRequestId()) || !correctionId(wire.getWorkspaceId())
                            || !correctionId(wire.getBaseCaptionArtifactId()) || !correctionId(wire.getBaseCaptionVersionId())
                            || !correctionId(wire.getParentTranscriptVersionRef()) || !correctionId(wire.getExpectedSourceVersionId())
                            || wire.getOriginalText().isBlank() || wire.getCorrectedText().isBlank()
                            || wire.getOriginalText().equals(wire.getCorrectedText())
                            || wire.getOriginalText().length() > 1_000_000 || wire.getCorrectedText().length() > 1_000_000
                            || wire.getOriginalText().contains("\0") || wire.getCorrectedText().contains("\0")) {
                        throw Status.INVALID_ARGUMENT.withDescription("EXACT_TEXT_ONLY_CORRECTION_REQUIRED").asRuntimeException();
                    }
                    var request = new MediaDevCaptionRuntime.TranscriptRevisionRequest(wire.getRequestId(),
                            wire.getBaseCaptionArtifactId(), wire.getBaseCaptionVersionId(), wire.getCorrectedText());
                    var context = registrationContext(credential, verifier, membership, wire.getWorkspaceId(), request.requestId());
                    context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
                    context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
                    captions.requireCorrectionBase(context, tenant, principal, request, wire.getParentTranscriptVersionRef(),
                            wire.getExpectedSourceVersionId(), wire.getOriginalText());
                    if (Context.current().isCancelled()) throw Status.CANCELLED.asRuntimeException();
                    var result = captions.reviseTranscript(context, tenant, principal, request);
                    context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
                    context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
                    if (Context.current().isCancelled()) throw Status.CANCELLED.asRuntimeException();
                    var transcript = result.lineage().get("transcript");
                    if (!(transcript instanceof Map<?, ?> ref) || !(ref.get("artifactId") instanceof String id)
                            || id.isBlank()) throw Status.UNAVAILABLE.withDescription("STT_OUTCOME_UNKNOWN").asRuntimeException();
                    response.onNext(com.ghatana.stt.core.grpc.proto.CorrectionResponse.newBuilder()
                            .setAccepted(true).setTranscriptId(id).setRevision(1).setAdmissionStatus("CANDIDATE")
                            .setMessage("Candidate text revision saved without model adaptation").build());
                    response.onCompleted();
                } catch (MediaDevCaptionRuntime.CaptionRefusedException refused) {
                    response.onError((refused.status() == 409 ? Status.ABORTED
                            : refused.code().contains("RIGHTS") ? Status.PERMISSION_DENIED : Status.FAILED_PRECONDITION)
                            .withDescription(refused.code()).asRuntimeException());
                } catch (RuntimeException failure) {
                    response.onError(transcriptionStatus(failure));
                }
            }

            @Override public io.grpc.stub.StreamObserver<AudioChunk> streamTranscribe(
                    io.grpc.stub.StreamObserver<Transcription> response) {
                AtomicReference<BoundSession> bound = new AtomicReference<>();
                CanonicalSttStreamGateway gateway = (identity, streamId, token) -> {
                    BoundSession session;
                    try { session = open(runtime, speech, verifier, membership, identity, streamId, token); }
                    catch (RuntimeException failure) { throw streamFailure("open", failure); }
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

    private static boolean correctionId(String id) {
        return !id.isBlank() && id.length() <= 256 && id.equals(id.strip())
                && id.chars().noneMatch(Character::isISOControl);
    }

    private static boolean speechReady(MediaDevSpeechRuntime speech) {
        return speech.sttProvider() != null && speech.sttProvider().ready();
    }

    private static java.util.Optional<ModelInfo> modelInfo(MediaDevSpeechRuntime speech) {
        if (!speechReady(speech)) return java.util.Optional.empty();
        var manifest = speech.sttProvider().install().manifest();
        long bytes = manifest.files().stream()
                .filter(file -> file.role() == com.ghatana.media.runtime.localmodel.LocalModelManifest.FileRole.WEIGHTS)
                .mapToLong(com.ghatana.media.runtime.localmodel.LocalModelManifest.FileEntry::sizeBytes).sum();
        return java.util.Optional.of(ModelInfo.newBuilder().setModelId(manifest.modelId())
                .setName(manifest.modelKey()).setVersion(manifest.source().revision()).setSizeBytes(bytes)
                .addAllLanguages(new java.util.TreeSet<>(manifest.verifiedLanguages())).setIsLoaded(false).build());
    }

    private static MediaDevSpeechRuntime.TranscribeRequest transcriptionRequest(
            com.ghatana.stt.core.grpc.proto.TranscribeRequest wire) {
        if (!wire.getAudioData().isEmpty() || wire.getSampleRate() != 0 || !wire.getProfileId().isEmpty()
                || wire.hasOptions() && wire.getOptions().getSerializedSize() != 0 || !wire.getJobId().isEmpty()
                || !wire.getCorrelationId().isEmpty() || !wire.getConsentStatus().isEmpty()
                || !wire.getRetentionPolicy().isEmpty() || wire.getArtifactId().isBlank()
                || wire.getArtifactVersionId().isBlank() || wire.getWorkspaceId().isBlank()
                || wire.getArtifactId().length() > 256 || wire.getArtifactVersionId().length() > 256
                || wire.getWorkspaceId().length() > 128 || !wire.getWorkspaceId().equals(wire.getWorkspaceId().strip())
                || wire.getArtifactId().chars().anyMatch(Character::isISOControl)
                || wire.getArtifactVersionId().chars().anyMatch(Character::isISOControl)
                || wire.getWorkspaceId().chars().anyMatch(Character::isISOControl)) {
            throw Status.INVALID_ARGUMENT.withDescription("EXACT_REGISTERED_SOURCE_REQUIRED").asRuntimeException();
        }
        try {
            return new MediaDevSpeechRuntime.TranscribeRequest(wire.getRequestId(), wire.getArtifactId(),
                    wire.getArtifactVersionId(), wire.getLanguage());
        } catch (IllegalArgumentException invalid) {
            throw Status.INVALID_ARGUMENT.withDescription("INVALID_TRANSCRIPTION_REQUEST").asRuntimeException();
        }
    }

    private static Throwable transcriptionStatus(RuntimeException failure) {
        if (failure instanceof io.grpc.StatusRuntimeException grpc) return grpc;
        if (failure instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException) {
            return Status.NOT_FOUND.withDescription("SOURCE_VERSION_UNAVAILABLE").asRuntimeException();
        }
        if (failure instanceof MediaDevCaptionRuntime.CaptionRegistrationFailedException) {
            return Status.UNAVAILABLE.withDescription("STT_OUTCOME_UNKNOWN").asRuntimeException();
        }
        if (failure instanceof MediaDevSpeechRuntime.SpeechRefusedException
                || failure instanceof MediaDevSpeechRuntime.SpeechRequestReusedException
                || failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityDeniedException
                || failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException
                || failure instanceof MediaDevRequestLedger.LedgerRefusedException
                || failure instanceof MediaDevRenderAdmission.CapacityExhaustedException) {
            return MediaCanonicalTtsGrpcBinding.status(failure);
        }
        Throwable cause = failure;
        for (int depth = 0; depth < 4 && cause.getCause() != null && cause.getCause() != cause; depth++) {
            cause = cause.getCause();
        }
        // Exception messages and stack traces can contain source data or credentials.
        LOG.warn("STT unary failed failureType={} causeType={}",
                failure.getClass().getSimpleName(), cause.getClass().getSimpleName());
        return Status.UNAVAILABLE.withDescription("STT_OUTCOME_UNKNOWN").asRuntimeException();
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
        var artifact = runtime.artifact(tenant, principal, new MediaArtifactVersionReference(artifactId, versionId))
                .orElseThrow(() ->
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
                return accept(chunk, () -> false);
            }
            @Override public Transcription accept(AudioChunk chunk, java.util.function.BooleanSupplier cancelled) {
              try {
                if (terminal || !streamId.equals(chunk.getSessionId()) || chunk.getSequence() != accepted + 1) {
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
                }
                var call = MediaDevSpeechRuntime.streamCancellation();
                String partial = speechStream.acceptExternalFrame(chunk.getSequence(), chunk.getTimestampMs(),
                        chunk.getAudioData().toByteArray(), () -> cancelled.getAsBoolean() || call.isCancelled());
                accepted++;
                return partial == null ? null : Transcription.newBuilder().setText(partial).setSessionId(streamId)
                        .setAcceptedSequenceSnapshot(accepted).setRevision(Math.toIntExact(accepted))
                        .setDurableResumeEnabled(speechStream.durableResumeEnabled()).build();
              } catch (RuntimeException failure) { throw streamFailure("frame", failure); }
            }
            @Override public Transcription finish() {
                return finish(() -> false);
            }
            @Override public Transcription finish(java.util.function.BooleanSupplier cancelled) {
              try {
                if (terminal) throw Status.FAILED_PRECONDITION.asRuntimeException();
                terminal = true;
                var call = MediaDevSpeechRuntime.streamCancellation();
                String text = speechStream.finishExternal(() -> cancelled.getAsBoolean() || call.isCancelled());
                return Transcription.newBuilder().setText(text).setIsFinal(true).setSessionId(streamId)
                        .setAcceptedSequenceSnapshot(accepted).setRevision(Math.toIntExact(accepted + 1))
                        .setDurableResumeEnabled(speechStream.durableResumeEnabled())
                        .setFinality(StreamFinality.STREAM_FINALITY_ACKNOWLEDGED).build();
              } catch (RuntimeException failure) { throw streamFailure("finish", failure); }
            }
            @Override public void close() { terminal = true; closed = true; speechStream.disposeExternal(); }
        };
    }

    /** Preserve typed authorization failures while keeping stream diagnostics free of user content. */
    static io.grpc.StatusRuntimeException streamFailure(String stage, RuntimeException failure) {
        if (failure instanceof io.grpc.StatusRuntimeException grpc) return grpc;
        String code = failure instanceof MediaDevSpeechRuntime.SpeechRefusedException refused
                && refused.code().matches("[A-Z0-9_]{1,100}") ? refused.code()
                : failure instanceof MediaDevRequestLedger.LedgerRefusedException refused
                && refused.code().matches("[A-Z0-9_]{1,100}") ? refused.code() : "UNCLASSIFIED";
        Throwable cause = failure.getCause();
        LOG.warn("STT stream failure stage={} failureType={} causeType={} code={}", stage,
                failure.getClass().getSimpleName(), cause == null ? "none" : cause.getClass().getSimpleName(), code);
        if ("STREAM_SOURCE_MISMATCH".equals(code)) {
            return Status.FAILED_PRECONDITION.withDescription("STT_STREAM_SOURCE_MISMATCH").asRuntimeException();
        }
        return (io.grpc.StatusRuntimeException) transcriptionStatus(failure);
    }
}
