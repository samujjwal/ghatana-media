package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.GrpcInterceptorChain;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import com.ghatana.tts.core.grpc.proto.AudioChunk;
import com.ghatana.tts.core.grpc.proto.AudioFormat;
import com.ghatana.tts.core.grpc.proto.SynthesizeRequest;
import com.ghatana.tts.core.grpc.proto.TTSServiceGrpc;
import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Embeddable DEV-only stock synthesis stream. The host installs this complete definition on its
 * secure gRPC transport. Recovery reads the existing ledger entry and never dispatches synthesis.
 */
public final class MediaCanonicalTtsGrpcBinding {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaCanonicalTtsGrpcBinding.class);
    private final ServerServiceDefinition definition;

    public static MediaCanonicalTtsGrpcBinding create(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            MediaWorkspaceSelectionStore selections, Map<String, String> environment, Clock clock) {
        if (!runtime.config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV TTS requires the isolated development profile");
        }
        var verifier = OidcAccessTokenVerifier.fromEnvironment(environment, clock)
                .orElseThrow(() -> new IllegalStateException("canonical TTS requires configured OIDC verification"));
        return new MediaCanonicalTtsGrpcBinding(runtime, speech, selections, verifier,
                new MediaSharedWorkspaceMembership(AuthGatewayClient.getInstance(), clock));
    }

    MediaCanonicalTtsGrpcBinding(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            MediaWorkspaceSelectionStore selections, OidcAccessTokenVerifier verifier,
            MediaSharedWorkspaceMembership membership) {
        if (!Objects.requireNonNull(runtime).config().isolatedDevelopmentExecution()) {
            throw new IllegalStateException("canonical DEV TTS requires the isolated development profile");
        }
        Objects.requireNonNull(speech);
        if (!speech.hasDurableRequestLedger()) {
            throw new IllegalStateException("canonical DEV TTS requires a durable request ledger");
        }
        Objects.requireNonNull(selections);
        Objects.requireNonNull(verifier);
        Objects.requireNonNull(membership);
        // Each stream repeatedly checks live Shared membership. Bound those remote checks
        // separately from artifact read admission so concurrent delivery cannot exhaust
        // the gateway's database pool. No membership decisions are cached or reused.
        var membershipReads = new MediaDevSpeechReadAdmission(2, java.time.Duration.ofSeconds(60));
        var interceptors = new ArrayList<>(GrpcInterceptorChain.build());
        interceptors.add(MediaCanonicalSttGrpcBinding.oidcInterceptor(verifier, Set.of(
                TTSServiceGrpc.getStreamSynthesizeMethod().getFullMethodName(),
                TTSServiceGrpc.getRecoverStreamSynthesisMethod().getFullMethodName())));
        var service = new TTSServiceGrpc.TTSServiceImplBase() {
            @Override public void streamSynthesize(SynthesizeRequest request, StreamObserver<AudioChunk> response) {
                deliver(request, response, false);
            }
            @Override public void recoverStreamSynthesis(SynthesizeRequest request, StreamObserver<AudioChunk> response) {
                deliver(request, response, true);
            }
            private void deliver(SynthesizeRequest wire, StreamObserver<AudioChunk> response, boolean replayOnly) {
                try {
                    var credential = MediaCanonicalSttGrpcBinding.verifiedCredential(JwtServerInterceptor.verifiedIdentity());
                    String tenant = credential.identity().tenantId(), principal = credential.identity().principalId();
                    if (!tenant.equals(wire.getTenantId())) throw Status.PERMISSION_DENIED.asRuntimeException();
                    String workspace = wire.getWorkspaceId();
                    requireSelection(selections, tenant, principal, workspace);
                    var request = request(wire);
                    var liveAuthority = MediaCanonicalSttGrpcBinding.registrationContext(
                            credential, verifier, membership, workspace, request.requestId());
                    var authority = new MediaDevProjectRenderRuntime.RegistrationContext(
                            liveAuthority.authenticatedPrincipal(), workspace, request.requestId(),
                            scope -> membershipReads.call(() -> liveAuthority.authorize(scope)));
                    var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                            authority.authenticatedPrincipal(), workspace, request.requestId(), scope -> {
                                requireSelection(selections, tenant, principal, workspace);
                                return authority.authorize(scope);
                            });
                    context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
                    requireReady(response);
                    var stream = speech.prepareSynthesisStream(context, tenant, principal, request, replayOnly);
                    var cursor = new long[] {0, 0};
                    var finalSeen = new boolean[] {false};
                    stream.deliver(event -> {
                        requireReady(response);
                        context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
                        if (finalSeen[0]) throw Status.INTERNAL.asRuntimeException();
                        if ("audio".equals(event.get("event"))) {
                            long sequence = ((Number) event.get("sequence")).longValue();
                            long offset = ((Number) event.get("sampleStart")).longValue();
                            int rate = ((Number) event.get("sampleRate")).intValue();
                            byte[] bytes = Base64.getDecoder().decode((String) event.get("data"));
                            if (sequence != cursor[0] || offset != cursor[1] || rate != 24_000
                                    || bytes.length == 0 || bytes.length % 2 != 0
                                    || bytes.length > MediaDevSpeechSynthesisStream.CHUNK_SAMPLES * 2) {
                                throw Status.INTERNAL.asRuntimeException();
                            }
                            response.onNext(AudioChunk.newBuilder().setAudioData(ByteString.copyFrom(bytes))
                                    .setSampleRate(rate).setTimestampMs(offset * 1000 / rate)
                                    .setSequence(sequence).setSampleOffset(offset).build());
                            cursor[0]++;
                            cursor[1] += bytes.length / 2;
                        } else if ("final".equals(event.get("event"))) {
                            long count = ((Number) event.get("sampleCount")).longValue();
                            int rate = ((Number) event.get("sampleRate")).intValue();
                            String artifact = (String) event.get("artifactId");
                            String version = (String) event.get("artifactVersionId");
                            String sha = (String) event.get("sha256");
                            if (cursor[0] == 0 || count != cursor[1] || rate != 24_000 || artifact == null
                                    || artifact.isBlank() || version == null || version.isBlank()
                                    || sha == null || !sha.matches("[0-9a-f]{64}")) {
                                throw Status.INTERNAL.asRuntimeException();
                            }
                            response.onNext(AudioChunk.newBuilder().setIsFinal(true).setSampleRate(rate)
                                    .setSequence(cursor[0]).setSampleOffset(count).setTimestampMs(count * 1000 / rate)
                                    .setArtifactId(artifact).setArtifactVersionId(version).setSha256(sha)
                                    .setSampleCount(count).setReplayed(Boolean.TRUE.equals(event.get("replayed"))).build());
                            finalSeen[0] = true;
                        } else throw Status.INTERNAL.asRuntimeException();
                    });
                    if (!finalSeen[0]) throw Status.UNAVAILABLE.withDescription("TTS_OUTCOME_UNKNOWN").asRuntimeException();
                    response.onCompleted();
                } catch (RuntimeException | IOException failure) {
                    if (Context.current().isCancelled() || response instanceof ServerCallStreamObserver<?> server
                            && server.isCancelled()) return;
                    Throwable mapped = status(failure);
                    if (mapped instanceof io.grpc.StatusRuntimeException grpc
                            && "TTS_OUTCOME_UNKNOWN".equals(grpc.getStatus().getDescription())) {
                        // Keep diagnostics useful without logging request text, tokens, or exception messages.
                        LOG.warn("MEDIA_TTS_STREAM_FAILURE type={} origin={}", failure.getClass().getName(), failureOrigin(failure));
                    }
                    response.onError(mapped);
                }
            }
        };
        definition = ServerInterceptors.intercept(service, interceptors);
    }

    public ServerServiceDefinition serviceDefinition() { return definition; }

    private static void requireSelection(MediaWorkspaceSelectionStore selections, String tenant,
            String principal, String workspace) {
        if (workspace == null || workspace.isBlank() || !workspace.equals(workspace.strip())
                || workspace.length() > 128 || workspace.chars().anyMatch(Character::isISOControl)) {
            throw Status.INVALID_ARGUMENT.withDescription("WORKSPACE_REQUIRED").asRuntimeException();
        }
        try {
            if (!selections.selectedWorkspace(new Actor(tenant, principal)).filter(workspace::equals).isPresent()) {
                throw Status.PERMISSION_DENIED.withDescription("WORKSPACE_SELECTION_MISMATCH").asRuntimeException();
            }
        } catch (io.grpc.StatusRuntimeException denied) { throw denied; }
        catch (RuntimeException unavailable) {
            throw Status.UNAVAILABLE.withDescription("WORKSPACE_SELECTION_UNAVAILABLE").asRuntimeException();
        }
    }

    private static MediaDevSpeechRuntime.SynthesizeRequest request(SynthesizeRequest wire) {
        if (wire.getRequestId().isBlank() || wire.getVoiceId().isBlank() || !wire.getProfileId().isEmpty()
                || !wire.getArtifactId().isEmpty() || !wire.getJobId().isEmpty()
                || !wire.getConsentStatus().isEmpty() || !wire.getRetentionPolicy().isEmpty()
                || !wire.getCorrelationId().isEmpty()) {
            throw Status.INVALID_ARGUMENT.withDescription("EXACT_STOCK_REQUEST_REQUIRED").asRuntimeException();
        }
        var options = wire.getOptions();
        double speed = options.getSpeed() == 0 ? 1 : options.getSpeed();
        double energy = options.getEnergy() == 0 ? 1 : options.getEnergy();
        if (!Double.isFinite(speed) || !Double.isFinite(energy) || !Float.isFinite(options.getPitch())
                || options.getPitch() != 0 || energy != 1
                || !options.getEmotion().isBlank() && !"neutral".equals(options.getEmotion().toLowerCase(Locale.ROOT))
                || options.getOutputFormat() != AudioFormat.AUDIO_FORMAT_UNSPECIFIED
                && options.getOutputFormat() != AudioFormat.AUDIO_FORMAT_PCM_S16LE) {
            throw Status.INVALID_ARGUMENT.withDescription("TTS_CONTROL_NOT_ADMITTED").asRuntimeException();
        }
        try {
            return new MediaDevSpeechRuntime.SynthesizeRequest(wire.getRequestId(), wire.getText(),
                    wire.getVoiceId(), speed, options.getLanguage(), null, null);
        } catch (IllegalArgumentException invalid) {
            throw Status.INVALID_ARGUMENT.withDescription("INVALID_TTS_REQUEST").asRuntimeException();
        }
    }

    private static void requireReady(StreamObserver<AudioChunk> response) {
        long start = System.nanoTime();
        while (true) {
            if (Context.current().isCancelled() || Thread.currentThread().isInterrupted()
                    || response instanceof ServerCallStreamObserver<?> server && server.isCancelled()) {
                throw Status.CANCELLED.asRuntimeException();
            }
            if (!(response instanceof ServerCallStreamObserver<?> server) || server.isReady()) return;
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(30)) {
                throw Status.DEADLINE_EXCEEDED.withDescription("TTS_STREAM_BACKPRESSURE").asRuntimeException();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    static Throwable status(Exception failure) {
        if (failure instanceof io.grpc.StatusRuntimeException grpc) return grpc;
        if (failure instanceof MediaDevRenderAdmission.CapacityExhaustedException) {
            return Status.RESOURCE_EXHAUSTED.withDescription(MediaDevRenderAdmission.CAPACITY_CODE).asRuntimeException();
        }
        if (failure instanceof MediaDevSpeechRuntime.SpeechRefusedException refused) {
            return (refused.status() == 403 ? Status.PERMISSION_DENIED
                    : refused.status() == 422 ? Status.INVALID_ARGUMENT : Status.UNAVAILABLE)
                    .withDescription(refused.code()).asRuntimeException();
        }
        if (failure instanceof MediaDevSpeechRuntime.SpeechRequestReusedException) {
            return Status.ALREADY_EXISTS.withDescription("REQUEST_ID_REUSED").asRuntimeException();
        }
        if (failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityDeniedException) {
            return Status.PERMISSION_DENIED.withDescription("WORKSPACE_ACCESS_DENIED").asRuntimeException();
        }
        if (failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException) {
            return Status.UNAVAILABLE.withDescription("WORKSPACE_AUTHORITY_UNAVAILABLE").asRuntimeException();
        }
        if (failure instanceof MediaDevRequestLedger.LedgerRefusedException refused) {
            return (refused.status() == 409 ? Status.ALREADY_EXISTS : Status.UNAVAILABLE)
                    .withDescription(refused.code()).asRuntimeException();
        }
        return Status.UNAVAILABLE.withDescription("TTS_OUTCOME_UNKNOWN").asRuntimeException();
    }

    private static String failureOrigin(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; depth < 4 && current.getCause() != null && current.getCause() != current; depth++) {
            current = current.getCause();
        }
        for (StackTraceElement frame : current.getStackTrace()) {
            if (frame.getClassName().startsWith("com.ghatana.")) {
                return current.getClass().getName() + "@" + frame.getClassName() + "." + frame.getMethodName()
                        + ":" + frame.getLineNumber();
            }
        }
        return current.getClass().getName();
    }
}
