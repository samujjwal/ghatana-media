package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.function.LongSupplier;

import static com.ghatana.media.launcher.MediaDevSpeechRuntime.Operation.SPEECH_TO_TEXT;
import static com.ghatana.media.launcher.MediaDevSpeechRuntime.SpeechRefusedException;

/** DEV_ONLY pull transcription of an exact registered WAV through the canonical audio session. */
final class MediaDevSpeechStream {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaDevSpeechStream.class);
    private enum ReplayRefusal { FRAME_ORDER, FRAME_BYTES_OR_CLOCK, HEAD_RANGE, HISTORY, HEAD_CHANGED }
    static final int SAMPLE_RATE = 16_000;
    static final int FRAME_BYTES = SAMPLE_RATE * 2 * 5;
    private static final int PARTIAL_EVERY_FRAMES = 1;

    @FunctionalInterface interface EventSink { void emit(Map<String, Object> event) throws IOException; }

    private final MediaRuntime runtime;
    private final MediaDevSpeechRuntime speech;
    private final LocalWhisperCppSttProvider provider;
    private final MediaDevSpeechRuntime.SpeechRightsGate gate;
    private final Duration budget;
    private final LongSupplier nanoTime;
    private final MediaDevProjectRenderRuntime.RegistrationContext context;
    private final String tenant;
    private final String principal;
    private final MediaDevSpeechRuntime.TranscribeRequest request;
    private final MediaArtifact source;
    private final String evidence;
    private final String sourceRef;
    private final byte[] pcm;
    private final CanonicalStreamFramePort port;
    private final String streamId;
    private boolean recoveredEos;
    private long externalNext = 1;
    private long replayLast = -1;
    private long replayStoreVersion = -1;
    private boolean externalInitialized;
    private String connectionToken;
    private long externalStartedNanos;
    private boolean externalStarted;
    private boolean durableResumeVerified;
    private boolean durableResumeChecked;

    private MediaDevSpeechStream(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            LocalWhisperCppSttProvider provider, MediaDevSpeechRuntime.SpeechRightsGate gate, Duration budget,
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            MediaDevSpeechRuntime.TranscribeRequest request, MediaArtifact source, String evidence,
            String sourceRef, byte[] pcm, CanonicalStreamFramePort port, String streamId, LongSupplier nanoTime) {
        this.runtime = runtime; this.speech = speech; this.provider = provider; this.gate = gate; this.budget = budget;
        this.nanoTime = nanoTime;
        this.context = context; this.tenant = tenant; this.principal = principal; this.request = request;
        this.source = source; this.evidence = evidence; this.sourceRef = sourceRef; this.pcm = pcm;
        this.port = port; this.streamId = streamId;
    }

    static MediaDevSpeechStream prepare(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            LocalWhisperCppSttProvider provider, MediaDevSpeechRuntime.SpeechRightsGate gate, Duration budget,
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            MediaDevSpeechRuntime.TranscribeRequest request, String streamId, String token) {
        return prepare(runtime, speech, provider, gate, budget, context, tenant, principal, request, streamId, token,
                System::nanoTime);
    }

    static MediaDevSpeechStream prepare(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            LocalWhisperCppSttProvider provider, MediaDevSpeechRuntime.SpeechRightsGate gate, Duration budget,
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            MediaDevSpeechRuntime.TranscribeRequest request, String streamId, String token, LongSupplier nanoTime) {
        if (streamId == null || !streamId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || token == null || token.isBlank() || token.length() > 512) {
            throw new IllegalArgumentException("a bounded canonical stream ID and connection token are required");
        }
        if (!request.requestId().equals(requestId(tenant, principal, streamId, request.artifactId(),
                request.artifactVersionId()))) throw bindingUnavailable();
        VerifiedSource verified = verifiedSource(runtime, provider, gate, tenant, principal, request);
        MediaArtifact source = verified.artifact();
        byte[] pcm = verified.pcm();
        String ref = sourceRef(source.artifactId(), source.versionId());
        var port = runtime.devSpeechAudioStreamFramePort(tenant, principal, streamId, token, context.workspaceId(), request.language());
        var stream = new MediaDevSpeechStream(runtime, speech, provider, gate, budget, context, tenant, principal,
                request, source, verified.evidence(), ref, pcm, port, streamId, nanoTime);
        stream.connectionToken = token;
        if (port.currentBinding(tenant, streamId, principal).isPresent()) stream.binding();
        else stream.recoverEos(token);
        return stream;
    }

    record VerifiedSource(MediaArtifact artifact, String evidence, byte[] pcm) { }

    static VerifiedSource verifiedSource(MediaRuntime runtime, LocalWhisperCppSttProvider provider,
            MediaDevSpeechRuntime.SpeechRightsGate gate, String tenant, String principal,
            MediaDevSpeechRuntime.TranscribeRequest request) {
        if (provider == null || provider.runner() == null) throw unavailable();
        if (!provider.install().manifest().verifiedLanguages().contains(request.language())) {
            throw new SpeechRefusedException(422, "LANGUAGE_UNSUPPORTED", "the local profile does not admit this language");
        }
        MediaArtifact source = runtime.artifact(tenant, principal,
                        new MediaArtifactVersionReference(request.artifactId(), request.artifactVersionId()))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!java.util.Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave")
                .contains(source.contentType().toLowerCase(java.util.Locale.ROOT))
                || source.sizeBytes() > MediaDevSpeechRuntime.MAX_SOURCE_BYTES) {
            throw new SpeechRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED", "stream source must be a bounded PCM WAV");
        }
        MediaDevSpeechRuntime.SpeechRightsGate.Decision rights;
        try { rights = gate.authorize(tenant, principal, SPEECH_TO_TEXT, source); }
        catch (RuntimeException failure) { rights = null; }
        if (rights == null) rights = MediaDevSpeechRuntime.SpeechRightsGate.Decision.unavailable();
        MediaDevSpeechRuntime.requireAllowed(rights, SPEECH_TO_TEXT);
        if (rights.evidenceRef().isBlank()) throw new SpeechRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                "the source has no current rights evidence");
        var bytes = new ByteArrayOutputStream((int) source.sizeBytes());
        try {
            runtime.copyArtifactContent(tenant, principal, MediaArtifactVersionReference.from(source), bytes,
                    MediaDevSpeechRuntime.MAX_SOURCE_BYTES)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException failure) { throw new IllegalStateException("source readback failed", failure); }
        if (!source.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.toByteArray()))) {
            throw new SpeechRefusedException(422, "SOURCE_INTEGRITY_MISMATCH", "source bytes do not match the registered version");
        }
        byte[] pcm;
        try {
            var decoded = PcmWav.resample(PcmWav.decode(bytes.toByteArray()), SAMPLE_RATE);
            if (decoded.samples().length == 0 || decoded.samples().length > (MediaDevSpeechRuntime.MAX_SOURCE_BYTES - 44) / 2) {
                throw new SpeechRefusedException(422, "SPEECH_LIMIT_EXCEEDED", "decoded audio exceeds the stream limit");
            }
            ByteBuffer buffer = ByteBuffer.allocate(decoded.samples().length * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (short sample : decoded.samples()) buffer.putShort(sample);
            pcm = buffer.array();
        } catch (LocalSpeechException failure) {
            throw new SpeechRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED", "source WAV cannot be decoded");
        }
        return new VerifiedSource(source, rights.evidenceRef(), pcm);
    }

    /** The canonical stream must have been opened for this exact immutable artifact and PCM clock. */
    static String sourceRef(String artifactId, String versionId) { return "artifact:" + artifactId + "@" + versionId; }

    /** One stable finalization key per authenticated stream and exact source version. */
    static String requestId(String tenant, String principal, String streamId, String artifactId, String versionId) {
        String identity = String.join("\u0000", tenant, principal, streamId, sourceRef(artifactId, versionId));
        return "stt-stream-" + MediaDevProjectRenderRuntime.sha256Hex(identity.getBytes(StandardCharsets.UTF_8));
    }

    private void recoverEos(String token) {
        if (!runtime.streamConnectionTokenMatches(tenant, streamId, token)) throw bindingUnavailable();
        var session = runtime.stream(tenant, principal, streamId).orElseThrow(MediaDevSpeechStream::bindingUnavailable);
        long frames = (pcm.length + FRAME_BYTES - 1L) / FRAME_BYTES;
        if (session.streamKind() != StreamKind.AUDIO || !sourceRef.equals(session.sourceRef())
                || !sourceRef.equals(session.sourceVersion()) || !"pcm-16000".equals(session.clockDomainRef())
                || session.sequenceStart() != 0 || session.lastSequence() != frames
                || session.sourceCursor() == null || session.sourceCursor() != frames - 1
                || session.inFlightSequence() != null || session.finality() == StreamFinality.UNKNOWN
                || !(session.state() == StreamState.DRAINING && session.finality() == StreamFinality.NONE
                     || session.state() == StreamState.CLOSED && session.finality() == StreamFinality.FINAL_ACKNOWLEDGED)) {
            throw bindingUnavailable();
        }
        if (!runtime.terminalReceiptMatches(session, frames)) throw bindingUnavailable();
        recoveredEos = true;
        durableResumeVerified = runtime.durableDevSpeechStreamStore();
    }

    private CanonicalStreamFramePort.Binding binding() {
        var binding = port.currentBinding(tenant, streamId, principal).orElseThrow(MediaDevSpeechStream::bindingUnavailable);
        if (!sourceRef.equals(binding.sourceRef()) || !"pcm-16000".equals(binding.clockDomainRef())
                || binding.sequenceStart() != 0
                || binding.sourceVersion() != null && !sourceRef.equals(binding.sourceVersion())
                || binding.sourceCursor() != null && binding.sourceCursor() != binding.lastAcknowledgedSequence()) {
            throw bindingUnavailable();
        }
        return binding;
    }

    private boolean sourceCurrent() {
        try {
            context.authorize(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
            context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
            MediaArtifact current = runtime.artifact(tenant, principal, MediaArtifactVersionReference.from(source)).orElse(null);
            if (current == null || !source.versionId().equals(current.versionId()) || !source.sha256().equals(current.sha256())
                    || !provider.install().stillCurrent()) return false;
            MediaDevSpeechRuntime.requireCurrentSpeech(gate, tenant, principal, SPEECH_TO_TEXT, current, evidence);
            return runtime.devSpeechStreamDisclosureAllowed(tenant, principal, streamId, connectionToken);
        } catch (RuntimeException denied) { return false; }
    }

    private CanonicalStreamFramePort.Binding liveBinding() {
        var current = binding();
        if (current.leaseExpiresAt().isBefore(runtime.currentTime().plusSeconds(15))) {
            if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
            runtime.reconnectDevSpeechStream(tenant, principal, streamId, connectionToken, context.workspaceId());
            current = binding();
        }
        return current;
    }

    void execute(EventSink sink) throws IOException {
        long started = nanoTime.getAsLong();
        var cancellation = MediaDevSpeechRuntime.streamCancellation();
        int frames = (pcm.length + FRAME_BYTES - 1) / FRAME_BYTES;
        if (recoveredEos) {
            // EOS may have been acknowledged before the prior caller lost its response.
            // The final transcription may already have run, so recovery may only read the ledger.
            finish(sink, true, started, cancellation);
            return;
        }
        var current = binding();
        long next = current.lastAcknowledgedSequence() + 1;
        if (next < 0 || next > frames) throw bindingUnavailable();
        for (int sequence = (int) next; sequence < frames; sequence++) {
            Duration remaining = remainingBudget(started);
            if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
            current = liveBinding();
            if (current.lastAcknowledgedSequence() != sequence - 1L) throw bindingUnavailable();
            int start = sequence * FRAME_BYTES;
            byte[] frame = Arrays.copyOfRange(pcm, start, Math.min(pcm.length, start + FRAME_BYTES));
            var feedback = port.offerWithFeedback(current, new AudioStreamSession.DecodedFrame(sequence,
                    sequence * 5000L, frame, sourceRef, (long) sequence), this::sourceCurrent);
            requireAck(feedback, sequence);
            sink.emit(Map.of("event", "ack", "sequence", sequence, "scope", "DEV_ONLY"));
            if (feedback.backpressured()) throw new SpeechRefusedException(429, "STREAM_BACKPRESSURE",
                    "canonical stream is backpressured; resume the same stream");
            if ((sequence + 1) % PARTIAL_EVERY_FRAMES == 0 && sequence + 1 < frames) {
                if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
                byte[] prefix = Arrays.copyOfRange(pcm, 0, Math.min(pcm.length, start + frame.length));
                var samples = new short[prefix.length / 2];
                ByteBuffer input = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < samples.length; i++) samples[i] = input.getShort();
                try {
                    var runner = provider.runner();
                    if (runner == null) throw unavailable();
                    var result = runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "speech_stream_partial",
                            tenant, () -> {
                                try {
                                    return runner.transcribeTimed(PcmWav.encode(new PcmWav.Pcm(samples, SAMPLE_RATE)),
                                            request.language(), remaining, cancellation);
                                } catch (LocalSpeechException failure) { throw unavailable(); }
                            });
                    remainingBudget(started);
                    if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
                    var event = new java.util.LinkedHashMap<String, Object>();
                    event.put("event", "partial");
                    event.put("sequence", sequence);
                    event.put("text", result.transcription().text());
                    event.put("scope", "DEV_ONLY");
                    var alignment = result.alignment().filter(value -> value.words().size() <= 1024);
                    event.put("wordTimingBasis", alignment.map(value -> value.timingBasis()).orElse("UNAVAILABLE"));
                    alignment.ifPresent(value -> event.put("words", value.words().stream().map(word -> Map.of(
                            "text", word.text(), "startMillis", word.startMillis(), "endMillis", word.endMillis())).toList()));
                    sink.emit(event);
                } catch (MediaDevRenderAdmission.CapacityExhaustedException capacity) {
                    throw new SpeechRefusedException(429, "STREAM_BACKPRESSURE", "speech capacity is exhausted; resume the same stream");
                }
            }
        }
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        remainingBudget(started);
        current = liveBinding();
        remainingBudget(started);
        requireAck(port.endOfStreamWithFeedback(current, this::sourceCurrent), frames);
        finish(sink, false, started, cancellation);
    }

    /** Accept one exact source frame from a live gRPC connection. Wire sequences start at one. */
    String acceptExternalFrame(long wireSequence, long timestampMs, byte[] supplied) {
        return acceptExternalFrame(wireSequence, timestampMs, supplied, MediaDevSpeechRuntime.streamCancellation());
    }

    String acceptExternalFrame(long wireSequence, long timestampMs, byte[] supplied,
            BoundedProcessRunner.CancellationToken cancellation) {
        MediaDevSpeechRuntime.requireSpeechActive(cancellation, request.requestId());
        int frames = (pcm.length + FRAME_BYTES - 1) / FRAME_BYTES;
        if (wireSequence != externalNext || wireSequence > frames || supplied == null) {
            throw replayRefused(ReplayRefusal.FRAME_ORDER);
        }
        if (!externalStarted) {
            externalStartedNanos = nanoTime.getAsLong();
            externalStarted = true;
        }
        Duration remaining = remainingBudget(externalStartedNanos);
        int sequence = Math.toIntExact(wireSequence - 1);
        int start = sequence * FRAME_BYTES;
        byte[] expected = Arrays.copyOfRange(pcm, start, Math.min(pcm.length, start + FRAME_BYTES));
        if (timestampMs != sequence * 5000L || !java.security.MessageDigest.isEqual(expected, supplied)) {
            throw replayRefused(ReplayRefusal.FRAME_BYTES_OR_CLOCK);
        }
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        if (!externalInitialized) {
            externalInitialized = true;
            if (!recoveredEos) {
                var binding = binding();
                replayLast = binding.lastAcknowledgedSequence();
                replayStoreVersion = binding.storeVersion();
                if (replayLast >= frames) throw replayRefused(ReplayRefusal.HEAD_RANGE);
                verifyReplayHistory(binding);
                durableResumeVerified = replayLast >= 0 && runtime.durableDevSpeechStreamStore();
            }
        }
        if (recoveredEos || sequence <= replayLast) {
            if (!recoveredEos) refreshReplayBinding(binding());
            externalNext++;
            return null;
        }
        var current = liveBinding();
        // Lease renewal increments the store version. Accept it only after proving
        // that the exact same acknowledged source history remains at the new version.
        if (sequence == replayLast + 1) refreshReplayBinding(current);
        if (current.lastAcknowledgedSequence() != sequence - 1L) {
            throw replayRefused(ReplayRefusal.HEAD_CHANGED);
        }
        var feedback = port.offerWithFeedback(current, new AudioStreamSession.DecodedFrame(sequence,
                timestampMs, expected, sourceRef, (long) sequence), () -> !cancellation.isCancelled() && sourceCurrent());
        requireAck(feedback, sequence);
        if (!durableResumeChecked && !durableResumeVerified && runtime.durableDevSpeechStreamStore()) {
            // Advertise restart recovery only when this store can read the exact persisted frame history.
            durableResumeChecked = true;
            try { durableResumeVerified = matchesHistory(binding(), sequence); }
            catch (RuntimeException unavailable) { durableResumeVerified = false; }
        }
        if (feedback.backpressured()) throw new SpeechRefusedException(429, "STREAM_BACKPRESSURE",
                "canonical stream is backpressured; reconcile the same stream");
        externalNext++;
        if (sequence + 1 == frames) return null;
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        ByteBuffer input = ByteBuffer.wrap(pcm, 0, start + expected.length).order(ByteOrder.LITTLE_ENDIAN);
        short[] samples = new short[input.remaining() / 2];
        for (int i = 0; i < samples.length; i++) samples[i] = input.getShort();
        try {
            var runner = provider.runner();
            if (runner == null) throw unavailable();
            var result = runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "speech_stream_partial",
                    tenant, () -> {
                        try {
                            return runner.transcribe(PcmWav.encode(new PcmWav.Pcm(samples, SAMPLE_RATE)),
                                    request.language(), remaining, cancellation);
                        } catch (LocalSpeechException failure) { throw unavailable(); }
                    });
            remainingBudget(externalStartedNanos);
            MediaDevSpeechRuntime.requireSpeechActive(cancellation, request.requestId());
            if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
            return result.text();
        } catch (MediaDevRenderAdmission.CapacityExhaustedException capacity) {
            throw new SpeechRefusedException(429, "STREAM_BACKPRESSURE", "speech capacity is exhausted");
        }
    }

    private void refreshReplayBinding(CanonicalStreamFramePort.Binding current) {
        if (current.lastAcknowledgedSequence() != replayLast) {
            throw replayRefused(ReplayRefusal.HEAD_CHANGED);
        }
        if (current.storeVersion() != replayStoreVersion) {
            verifyReplayHistory(current);
            replayStoreVersion = current.storeVersion();
        }
    }

    /** Prove the entire acknowledged interval against the exact current store revision. */
    private void verifyReplayHistory(CanonicalStreamFramePort.Binding current) {
        if (replayLast < 0) {
            if (current.sourceVersion() != null || current.sourceCursor() != null) {
                throw replayRefused(ReplayRefusal.HEAD_CHANGED);
            }
            return;
        }
        if (!matchesHistory(current, replayLast)) throw replayRefused(ReplayRefusal.HISTORY);
    }

    private boolean matchesHistory(CanonicalStreamFramePort.Binding current, long last) {
        var session = runtime.stream(tenant, principal, streamId).orElse(null);
        return session != null && session.version() == current.storeVersion() && session.lastSequence() == last
                && runtime.matchesCaptureHistory(session, index -> {
                    if (index < 0 || index > last) return null;
                    int offset = Math.toIntExact(index * FRAME_BYTES);
                    byte[] frame = Arrays.copyOfRange(pcm, offset, Math.min(pcm.length, offset + FRAME_BYTES));
                    return new com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof(
                            CaptureGrpcProvider.fingerprint(MediaDevProjectRenderRuntime.sha256Hex(frame),
                                    index * 5000L, null, null), null);
                });
    }

    private static SpeechRefusedException replayRefused(ReplayRefusal reason) {
        LOG.warn("STT stream source replay refused reason={}", reason);
        return bindingUnavailable();
    }

    /** Finality requires every authoritative source frame, canonical EOS, and registered transcript readback. */
    String finishExternal() {
        return finishExternal(MediaDevSpeechRuntime.streamCancellation());
    }

    String finishExternal(BoundedProcessRunner.CancellationToken cancellation) {
        MediaDevSpeechRuntime.requireSpeechActive(cancellation, request.requestId());
        int frames = (pcm.length + FRAME_BYTES - 1) / FRAME_BYTES;
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        if (externalNext != frames + 1L) throw bindingUnavailable();
        remainingBudget(externalStartedNanos);
        if (!recoveredEos) {
            var current = liveBinding();
            if (current.lastAcknowledgedSequence() != frames - 1L) throw bindingUnavailable();
            remainingBudget(externalStartedNanos);
            requireAck(port.endOfStreamWithFeedback(current, () -> !cancellation.isCancelled() && sourceCurrent()), frames);
        }
        Map<String, Object> finalEvent = new java.util.LinkedHashMap<>();
        try { finish(finalEvent::putAll, recoveredEos, externalStartedNanos, cancellation); }
        catch (IOException impossible) { throw new IllegalStateException(impossible); }
        return (String) finalEvent.get("text");
    }

    boolean currentExternal() { return sourceCurrent(); }

    boolean durableResumeEnabled() { return durableResumeVerified; }

    String sourceDigest() { return source.sha256(); }

    /** Release the per-RPC decoded source buffer without changing canonical stream finality. */
    void disposeExternal() {
        Arrays.fill(pcm, (byte) 0);
        connectionToken = null;
    }

    private Duration remainingBudget(long started) {
        Duration remaining = budget.minusNanos(nanoTime.getAsLong() - started);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new SpeechRefusedException(503, "SPEECH_TIMEOUT", "the stream exceeded its processing budget");
        }
        return remaining;
    }

    private void finish(EventSink sink, boolean replayOnly, long started,
            BoundedProcessRunner.CancellationToken cancellation) throws IOException {
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        // Stream ACK is not transcript finality. The existing speech ledger registers and reads back the final output.
        var result = speech.transcribe(context, tenant, principal, request, replayOnly, remainingBudget(started), cancellation);
        MediaDevSpeechRuntime.requireSpeechActive(cancellation, request.requestId());
        remainingBudget(started);
        if (!sourceCurrent()) throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "source authority changed");
        sink.emit(Map.of("event", "final", "scope", "DEV_ONLY", "text", result.text(),
                "transcriptArtifactId", result.transcript().artifact().artifactId(),
                "transcriptVersionId", result.transcript().artifact().versionId(),
                "captionArtifactId", result.captions().artifact().artifactId(),
                "captionVersionId", result.captions().artifact().versionId()));
    }

    private static void requireAck(CanonicalStreamFramePort.OfferFeedback feedback, long sequence) {
        if (feedback.result().disposition() != CanonicalStreamFramePort.Disposition.ACKNOWLEDGED
                || feedback.result().acknowledgedSequence() != sequence) {
            throw new SpeechRefusedException(409, "STREAM_OUTCOME_UNCONFIRMED",
                    "canonical stream did not confirm the expected sequence; reconcile before retry");
        }
    }

    static SpeechRefusedException bindingUnavailable() {
        return new SpeechRefusedException(409, "STREAM_SOURCE_MISMATCH", "canonical stream is unavailable or bound to another source");
    }

    private static SpeechRefusedException unavailable() {
        return new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE", "verified local speech runtime is unavailable");
    }
}
