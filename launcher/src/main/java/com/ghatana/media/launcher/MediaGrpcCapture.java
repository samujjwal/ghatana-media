package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/** One deployment-selected mTLS peer. These pins restrict routing, never establish a source grant. */
final class MediaGrpcCapture implements AutoCloseable {
    private static final String PREFIX = "MEDIA_CAPTURE_GRPC_";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaGrpcCapture.class);
    private final CaptureGrpcClient client;
    private final int audioBatchFrames;
    private final int videoBatchFrames;
    private final Source audio;
    private final Source video;
    private final Source mixed;

    record Source(String ref, String version, String clock, long sequenceStart) {
        static Source read(Map<String, String> env, String kind) {
            if (env.keySet().stream().noneMatch(key -> key.startsWith(PREFIX + kind))) return null;
            return new Source(required(env, kind + "SOURCE_REF"), required(env, kind + "SOURCE_VERSION"),
                    required(env, kind + "CLOCK_EPOCH"), MediaGrpcCapture.sequenceStart(env, kind));
        }
    }

    MediaGrpcCapture(CaptureGrpcClient client, Source audio, Source video, Source mixed, int audioBatchFrames, int videoBatchFrames) {
        this.client = client;
        this.audioBatchFrames = audioBatchFrames;
        this.videoBatchFrames = videoBatchFrames;
        this.audio = audio;
        this.video = video;
        this.mixed = mixed;
    }

    /** The gRPC frame adapters use signed int sequences, including the terminal offer. */
    static long sequenceStart(Map<String, String> env, String kind) {
        String value = env.getOrDefault(PREFIX + kind + "SEQUENCE_START", "0");
        if (!value.matches("0|[1-9][0-9]{0,9}")) {
            throw new IllegalArgumentException("Invalid capture source sequence start");
        }
        long sequence = Long.parseLong(value);
        if (sequence > Integer.MAX_VALUE - 1L) {
            throw new IllegalArgumentException("Invalid capture source sequence start");
        }
        return sequence;
    }

    static Optional<MediaGrpcCapture> compose(Map<String, String> env) {
        if (env.keySet().stream().noneMatch(key -> key.startsWith(PREFIX))) return Optional.empty();
        Source audio = Source.read(env, "AUDIO_");
        Source video = Source.read(env, "VIDEO_");
        Source mixed = Source.read(env, "MULTIMODAL_");
        if (audio == null && video == null && mixed == null) throw new IllegalArgumentException("Missing capture source pins");
        String host = required(env, "HOST");
        int port = Integer.parseInt(required(env, "PORT"));
        int audioBatchFrames = audioBatchFrames(env);
        int videoBatchFrames = videoBatchFrames(env);
        long millis = Long.parseLong(env.getOrDefault(PREFIX + "TIMEOUT_MS", "5000"));
        if (port < 1 || port > 65535 || millis < 1 || millis > 30000 || host.contains("/") || host.contains("@")) {
            throw new IllegalArgumentException("Invalid capture endpoint or deadline");
        }
        try {
            var client = CaptureGrpcClient.connect(host, port, pem(env, "TRUST_ROOTS"), pem(env, "CLIENT_CERT"),
                    pem(env, "CLIENT_KEY"), Duration.ofMillis(millis));
            return Optional.of(new MediaGrpcCapture(client, audio, video, mixed, audioBatchFrames, videoBatchFrames));
        } catch (IOException invalid) {
            throw new IllegalStateException("Failed to initialize capture mTLS credentials", invalid);
        }
    }

    /** A deployment may lower the amount of audio admitted per pull, never exceed the protocol bound. */
    static int audioBatchFrames(Map<String, String> env) {
        String value = env.getOrDefault(PREFIX + "BATCH_FRAMES", Integer.toString(GrpcAudioSourceCapture.MAX_BATCH_FRAMES));
        final int frames;
        try {
            frames = Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid capture audio batch frame limit", invalid);
        }
        if (frames < 1 || frames > GrpcAudioSourceCapture.MAX_BATCH_FRAMES) {
            throw new IllegalArgumentException("Invalid capture audio batch frame limit");
        }
        return frames;
    }

    /** A deployment may lower video admission per pull without exceeding the protocol bound. */
    static int videoBatchFrames(Map<String, String> env) {
        String value = env.getOrDefault(PREFIX + "BATCH_VIDEO_FRAMES", Integer.toString(GrpcVideoSourceCapture.MAX_BATCH_FRAMES));
        final int frames;
        try {
            frames = Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid capture video batch frame limit", invalid);
        }
        if (frames < 1 || frames > GrpcVideoSourceCapture.MAX_BATCH_FRAMES) {
            throw new IllegalArgumentException("Invalid capture video batch frame limit");
        }
        return frames;
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(PREFIX + key);
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Missing or invalid " + PREFIX + key);
        }
        return value;
    }

    private static Path pem(Map<String, String> env, String key) {
        Path path = Path.of(required(env, key));
        if (!path.isAbsolute() || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("Expected readable absolute PEM path for " + PREFIX + key);
        }
        return path;
    }

    static final class Unavailable extends IllegalStateException { }

    private static final String VERSION_PIN = "capture.grpc.versionDigest";

    private Source selected(StreamKind kind) {
        var source = switch (kind) {
            case AUDIO -> audio;
            case VIDEO -> video;
            case MULTIMODAL -> mixed;
        };
        if (source == null) throw new Unavailable();
        return source;
    }

    private static String pin(String version) {
        return MediaDevProjectRenderRuntime.sha256Hex(version.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static boolean configuredSession(StreamSession session) {
        return session.metadata().containsKey(VERSION_PIN);
    }

    static boolean matchesVersion(StreamSession session, String version) {
        return !configuredSession(session) || version != null && pin(version).equals(session.metadata().get(VERSION_PIN));
    }

    CanonicalStreamSessionOpenRequest openRequest(StreamSessionRequest request) {
        var source = selected(request.streamKind());
        if (request.clockDomainRef() != null && !source.clock().equals(request.clockDomainRef())) {
            throw new IllegalArgumentException("Source clock mismatch");
        }
        // A checkpoint cannot be invented at open. Retain the configured version separately
        // so even a restart before the first ACK cannot switch the selected source version.
        var metadata = new java.util.LinkedHashMap<>(request.metadata());
        metadata.put(VERSION_PIN, pin(source.version()));
        var bound = new StreamSessionRequest(request.tenantId(), request.principalId(), request.correlationId(),
                request.streamKind(), request.providerHint(), request.maximumBufferedBytes(), request.leaseDuration(),
                metadata, request.governanceContext(), source.clock());
        return new CanonicalStreamSessionOpenRequest(bound, source.ref(), source.sequenceStart());
    }

    record BatchView(String disposition, int acknowledgedFrames, String lastSourceCursor) { }

    record CommittedView(String disposition, long sequence, String sourceCursor, long sessionVersion) { }

    /** The source peer authorizes metadata only; it never supplies an ACK or a payload here. */
    void inspectTerminal(MediaRuntime runtime, StreamSession session, long sequence) {
        Source source = selected(session.streamKind());
        String version = version(runtime, source, session.tenantId(), session.principalId(), session.sessionId());
        String workspace = runtime.streamWorkspaceId(session.tenantId(), session.principalId(), session.sessionId())
                .orElseThrow(Unavailable::new);
        Scope scope = Scope.newBuilder().setKind(Scope.Kind.valueOf(session.streamKind().name()))
                .setWorkspace(workspace).setTenant(session.tenantId()).setPrincipal(session.principalId())
                .setSession(session.sessionId()).setPurpose(String.valueOf(session.metadata().get("governance.purpose")))
                .setSource(source.ref()).setVersion(version).setSequenceStart(session.sequenceStart())
                .setClockEpoch(source.clock()).build();
        final Decision decision;
        try {
            decision = client.inspectTerminal(scope, sequence);
        } catch (RuntimeException unavailable) {
            throw new Unavailable();
        }
        if (decision.getStatus() == Decision.Status.DENIED || decision.getStatus() == Decision.Status.REVOKED) {
            throw new SecurityException("Terminal receipt is not currently authorized");
        }
        if (decision.getStatus() != Decision.Status.AUTHORIZED) throw new Unavailable();
    }

    /**
     * Read-only recovery after a lost capture response. The peer verifies the complete durable
     * prefix against its exact source index. An unknown provider outcome is never replayed here.
     */
    CommittedView committed(MediaRuntime runtime, StreamSession session, String token, long sequence) {
        String tenant = session.tenantId(), owner = session.principalId(), id = session.sessionId();
        if (!runtime.streamConnectionTokenMatches(tenant, id, token)) throw new SecurityException("Invalid stream token");
        Source source = selected(session.streamKind());
        String version = version(runtime, source, tenant, owner, id);
        if (!configuredSession(session) || session.inFlightSequence() != null
                || sequence < session.sequenceStart() || sequence > session.lastSequence()) {
            throw new IllegalStateException("No committed capture frame at this sequence");
        }
        String workspace = runtime.streamWorkspaceId(tenant, owner, id).orElseThrow(Unavailable::new);
        Scope scope = Scope.newBuilder().setKind(Scope.Kind.valueOf(session.streamKind().name()))
                .setWorkspace(workspace).setTenant(tenant).setPrincipal(owner).setSession(id)
                .setPurpose(String.valueOf(session.metadata().get("governance.purpose")))
                .setSource(source.ref()).setVersion(version).setSequenceStart(session.sequenceStart())
                .setClockEpoch(source.clock()).build();
        final Decision decision;
        try {
            decision = client.inspectCommitted(scope, sequence);
        } catch (RuntimeException unavailable) {
            throw new Unavailable();
        }
        if (decision.getStatus() == Decision.Status.DENIED || decision.getStatus() == Decision.Status.REVOKED) {
            throw new SecurityException("Capture receipt is not currently authorized");
        }
        if (decision.getStatus() != Decision.Status.AUTHORIZED) {
            throw new IllegalStateException("Capture receipt could not be established");
        }
        var current = runtime.stream(tenant, owner, id).orElseThrow(() -> new SecurityException("Stream unavailable"));
        if (current.version() != session.version() || !runtime.terminalReceiptDisclosureAllowed(current)) {
            throw new IllegalStateException("Capture session changed during receipt readback");
        }
        return new CommittedView("ACKNOWLEDGED", sequence,
                Long.toString(decision.getAuthorizedPosition().getCursor()), current.version());
    }

    BatchView pull(MediaRuntime runtime, StreamSession session, String token, long expectedSequence) {
        var source = selected(session.streamKind());
        if (!pin(source.version()).equals(session.metadata().get(VERSION_PIN)) || session.lastSequence() + 1 != expectedSequence
                || session.inFlightSequence() != null) {
            throw new IllegalStateException("Capture position or version changed");
        }
        String tenant = session.tenantId(), owner = session.principalId(), id = session.sessionId();
        String workspace = runtime.streamWorkspaceId(tenant, owner, id).orElseThrow(Unavailable::new);
        String version = version(runtime, source, tenant, owner, id);
        if (session.streamKind() == StreamKind.MULTIMODAL) {
            return client.captureMixed(runtime, session, token, workspace, source.ref(), version, source.clock(), expectedSequence);
        }
        if (session.streamKind() == StreamKind.AUDIO) {
            var result = runtime.captureAudioSource(tenant, owner, id, token, version, client.audio(workspace, expectedSequence, audioBatchFrames));
            if (result.disposition() == GrpcAudioSourceCapture.Disposition.UNKNOWN
                    || result.disposition() == GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN) {
                LOG.warn("Media audio capture {} after {} acknowledgements: {}",
                        result.disposition(), result.acknowledgedFrames(), result.reason());
            }
            return new BatchView(result.disposition().name(), result.acknowledgedFrames(), Long.toString(result.lastSourceCursor()));
        }
        var result = runtime.captureVideoSource(tenant, owner, id, token, version, client.video(workspace, expectedSequence, videoBatchFrames));
        return new BatchView(result.disposition().name(), result.acknowledgedFrames(), Long.toString(result.lastSourceCursor()));
    }

    private static String version(MediaRuntime runtime, Source source, String tenant, String principal, String id) {
        if (source == null) throw new IllegalStateException("Capture modality not configured");
        var session = runtime.stream(tenant, principal, id)
                .orElseThrow(() -> new SecurityException("Capture session unavailable"));
        if (!matchesVersion(session, source.version())
                || !source.ref().equals(session.sourceRef()) || !source.clock().equals(session.clockDomainRef())
                || source.sequenceStart() != session.sequenceStart()
                || session.sourceVersion() != null && !source.version().equals(session.sourceVersion())) {
            throw new SecurityException("Capture source does not match the canonical session");
        }
        return source.version();
    }

    GrpcAudioSourceCapture.Result audio(MediaRuntime runtime, String tenant, String principal, String id, String token) {
        return client.captureAudio(runtime, tenant, principal, id, token, version(runtime, audio, tenant, principal, id));
    }

    GrpcVideoSourceCapture.Result video(MediaRuntime runtime, String tenant, String principal, String id, String token) {
        return client.captureVideo(runtime, tenant, principal, id, token, version(runtime, video, tenant, principal, id));
    }

    @Override public void close() { client.close(); }
}
