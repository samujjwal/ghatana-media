package com.ghatana.stt.grpc;

import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.Transcription;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.security.MessageDigest;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicBoolean;

/** Binds one live RPC to one host-owned canonical session and rechecks rights on every effect. */
public final class CanonicalSttStreamObserver implements StreamObserver<AudioChunk> {
    private final StreamObserver<Transcription> response;
    private final JwtServerInterceptor.VerifiedIdentity identity;
    private final CanonicalSttStreamGateway gateway;
    private final Predicate<CanonicalSttStreamGateway.Source> authorize;
    private CanonicalSttStreamGateway.Session session;
    private CanonicalSttStreamGateway.Source source;
    private SttStreamSequenceValidator sequence;
    private byte[] token;
    private boolean terminal;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final io.grpc.Context rpcContext = io.grpc.Context.current();

    private boolean isCancelled() { return cancelled.get() || rpcContext.isCancelled(); }

    private boolean stopIfCancelled() {
        if (!isCancelled()) return false;
        terminal = true;
        release();
        return true;
    }

    /**
     * Bind a host-composed stream-only service to the verified interceptor identity. The host
     * predicate must resolve current source rights and consent for that identity and source.
     * It is called before dispatch and again before every disclosure.
     */
    public static StreamObserver<AudioChunk> bind(StreamObserver<Transcription> response,
            CanonicalSttStreamGateway gateway, Predicate<CanonicalSttStreamGateway.Source> currentRights) {
        java.util.Objects.requireNonNull(gateway, "gateway");
        java.util.Objects.requireNonNull(currentRights, "currentRights");
        // The host uses its verified OIDC principal format. The standalone STT service
        // retains its UUID-specific contract independently.
        var identity = JwtServerInterceptor.verifiedIdentity();
        if (identity == null || !validHostIdentity(identity.tenantId()) || !validHostIdentity(identity.subject())) {
            response.onError(Status.UNAUTHENTICATED.withDescription("STT_IDENTITY_REQUIRED").asRuntimeException());
            return new StreamObserver<>() {
                public void onNext(AudioChunk ignored) { }
                public void onError(Throwable ignored) { }
                public void onCompleted() { }
            };
        }
        return new CanonicalSttStreamObserver(response, identity, gateway, source -> {
            boolean allowed;
            try { allowed = currentRights.test(source); }
            catch (RuntimeException unavailable) {
                response.onError(Status.FAILED_PRECONDITION.withDescription("STT_RIGHTS_NOT_ADMITTED").asRuntimeException());
                return false;
            }
            if (!allowed) response.onError(Status.PERMISSION_DENIED.withDescription("STT_RIGHTS_DENIED").asRuntimeException());
            return allowed;
        });
    }

    private static boolean validHostIdentity(String value) {
        return value != null && value.length() <= 512
                && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]*");
    }

    CanonicalSttStreamObserver(StreamObserver<Transcription> response,
            JwtServerInterceptor.VerifiedIdentity identity, CanonicalSttStreamGateway gateway,
            Predicate<CanonicalSttStreamGateway.Source> authorize) {
        this.response = response;
        this.identity = identity;
        this.gateway = gateway;
        this.authorize = authorize;
        if (response instanceof ServerCallStreamObserver<?> server) {
            server.setOnCancelHandler(this::cancel);
        }
    }

    @Override public synchronized void onNext(AudioChunk chunk) {
        if (terminal || stopIfCancelled()) return;
        try {
            if (chunk == null || !chunk.getSessionId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || chunk.getSequenceToken().isEmpty() || chunk.getSequenceToken().size() > 512
                    || chunk.getSequence() < 1 || chunk.getSampleRate() != 16_000) {
                fail(Status.INVALID_ARGUMENT.withDescription("STT_STREAM_BINDING_REQUIRED"));
                return;
            }
            byte[] supplied = chunk.getSequenceToken().toByteArray();
            if (session == null) {
                sequence = new SttStreamSequenceValidator(chunk.getSessionId());
                sequence.accept(chunk.getSessionId(), chunk.getSequence(), chunk.getSampleRate(),
                        chunk.getTimestampMs(), chunk.getAudioData().size());
                token = supplied.clone();
                session = gateway.open(identity, chunk.getSessionId(), token.clone());
                if (session == null || (source = session.source()) == null) {
                    fail(Status.FAILED_PRECONDITION.withDescription("STT_STREAM_SOURCE_UNAVAILABLE"));
                    return;
                }
            } else {
                if (!MessageDigest.isEqual(token, supplied)) {
                    fail(Status.PERMISSION_DENIED.withDescription("STT_STREAM_TOKEN_CHANGED"));
                    return;
                }
                sequence.accept(chunk.getSessionId(), chunk.getSequence(), chunk.getSampleRate(),
                        chunk.getTimestampMs(), chunk.getAudioData().size());
            }
            if (!current()) return;
            Transcription result = session.accept(chunk, this::isCancelled);
            if (stopIfCancelled()) return;
            if (result != null) {
                if (result.getIsFinal() || result.getOutcomeUnknown() || !matchesSession(result)) {
                    fail(Status.UNAVAILABLE.withDescription("STT_STREAM_OUTCOME_UNKNOWN"));
                    return;
                }
                if (!current()) return;
                response.onNext(result);
            }
        } catch (SttStreamSequenceValidator.StreamInputException invalid) {
            fail((invalid.failure() == SttStreamSequenceValidator.Failure.NOT_ADMITTED
                    ? Status.FAILED_PRECONDITION : Status.INVALID_ARGUMENT).withDescription("STT_STREAM_INPUT_INVALID"));
        } catch (RuntimeException failure) {
            if (stopIfCancelled()) return;
            fail(safeStatus(failure));
        }
    }

    private boolean current() {
        if (stopIfCancelled()) return false;
        if (!source.equals(session.source())) {
            fail(Status.FAILED_PRECONDITION.withDescription("STT_STREAM_SOURCE_CHANGED"));
            return false;
        }
        if (!authorize.test(source)) {
            terminal = true; // Authorization already reported the refusal to the response.
            release();
            return false;
        }
        return !stopIfCancelled();
    }

    @Override public synchronized void onCompleted() {
        if (terminal || stopIfCancelled()) return;
        if (session == null) {
            fail(Status.INVALID_ARGUMENT.withDescription("STT_STREAM_EMPTY"));
            return;
        }
        try {
            if (!current()) return;
            Transcription result = session.finish(this::isCancelled);
            if (stopIfCancelled()) return;
            if (result == null || !result.getIsFinal() || result.getOutcomeUnknown() || !matchesSession(result)) {
                fail(Status.UNAVAILABLE.withDescription("STT_STREAM_OUTCOME_UNKNOWN"));
                return;
            }
            if (!current()) return;
            response.onNext(result);
            terminal = true;
            release();
            response.onCompleted();
        } catch (RuntimeException failure) {
            if (stopIfCancelled()) return;
            fail(safeStatus(failure));
        }
    }

    @Override public void onError(Throwable error) { cancel(); }

    /** A provider response must describe this RPC and its exact accepted input prefix. */
    private boolean matchesSession(Transcription result) {
        return sequence != null && sequence.sessionId().equals(result.getSessionId())
                && sequence.lastSequence() == result.getAcceptedSequenceSnapshot();
    }

    private void cancel() {
        // Signal the provider before waiting for an in-progress callback's lock.
        cancelled.set(true);
        synchronized (this) {
            if (terminal) return;
            terminal = true;
            release();
        }
    }

    private void fail(Status status) {
        if (terminal) return;
        terminal = true;
        release();
        response.onError(status.asRuntimeException());
    }

    private void release() {
        if (session != null) {
            try { session.close(); } catch (RuntimeException ignored) { }
            session = null;
        }
        if (token != null) java.util.Arrays.fill(token, (byte) 0);
    }

    private static Status safeStatus(RuntimeException failure) {
        Status status = failure instanceof StatusRuntimeException
                ? Status.fromThrowable(failure) : Status.UNAVAILABLE;
        return switch (status.getCode()) {
            case PERMISSION_DENIED, UNAUTHENTICATED, FAILED_PRECONDITION, RESOURCE_EXHAUSTED,
                    INVALID_ARGUMENT, ALREADY_EXISTS, ABORTED, CANCELLED, DEADLINE_EXCEEDED ->
                    Status.fromCode(status.getCode()).withDescription("STT_STREAM_NOT_CONFIRMED");
            default -> Status.UNAVAILABLE.withDescription("STT_STREAM_OUTCOME_UNKNOWN");
        };
    }
}
