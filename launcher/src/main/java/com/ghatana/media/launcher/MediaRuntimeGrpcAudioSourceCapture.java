package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import java.util.Objects;

/**
 * Creates the authenticated-source capture helper from the current canonical Media session binding.
 *
 * <p>The source version remains an explicit input from the trusted source integration. This adapter
 * does not authorize that version, qualify its clock, or establish source rights; the supplied
 * {@link GrpcAudioSourceCapture.AuthenticatedGrpcSource} must provide the current exact-source
 * authorization readback for every capture.</p>
 */
final class MediaRuntimeGrpcAudioSourceCapture {

    private final GrpcAudioSourceCapture capture;
    private final GrpcAudioSourceCapture.Request request;

    private MediaRuntimeGrpcAudioSourceCapture(
            GrpcAudioSourceCapture capture, GrpcAudioSourceCapture.Request request) {
        this.capture = capture;
        this.request = request;
    }

    /**
     * Binds capture to a currently connected session readback and this runtime's canonical frame port.
     * The source version is selected by the trusted source integration and is checked against source
     * authorization readback before any bytes are offered.
     */
    static MediaRuntimeGrpcAudioSourceCapture bind(
            MediaRuntime runtime,
            String tenantId,
            String principalId,
            String sessionId,
            String connectionToken,
            String trustedSourceVersion,
            GrpcAudioSourceCapture.AuthenticatedGrpcSource authenticatedSource) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(authenticatedSource, "authenticatedSource");
        CanonicalStreamFramePort port = runtime.audioStreamFramePort(
                tenantId, principalId, sessionId, connectionToken);
        CanonicalStreamFramePort.Binding binding = port.currentBinding(tenantId, sessionId, principalId)
                .orElseThrow(() -> new IllegalStateException(
                        "canonical Media stream binding is not currently available"));
        if (binding.sourceRef() == null || binding.clockDomainRef() == null) {
            throw new IllegalStateException("canonical Media stream is not bound to a source and clock domain");
        }
        if (binding.sourceVersion() != null
                && !binding.sourceVersion().equals(trustedSourceVersion)) {
            throw new SecurityException("source version does not match the canonical Media checkpoint");
        }
        GrpcAudioSourceCapture.Request request = new GrpcAudioSourceCapture.Request(
                binding.tenantId(), binding.streamId(), binding.principalId(), binding.purposeRef(),
                trustedSourceVersion, binding.sourceRef(), binding.sequenceStart(), binding.clockDomainRef());
        return new MediaRuntimeGrpcAudioSourceCapture(
                new GrpcAudioSourceCapture(port, authenticatedSource), request);
    }

    GrpcAudioSourceCapture.Result capture() {
        return capture.capture(request);
    }
}
